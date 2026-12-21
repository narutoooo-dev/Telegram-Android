-- v43_media_official: media delivery + official-representative verification.
-- NOT APPLIED by the media worker (file only, per task). Another worker may
-- also number a migration v43; this file is v43_media_official.
--
-- Media root cause (client, fixed in the same commit): storage RLS
-- media_member_write requires media/<chat_id>/<uid>/<file>, but the client
-- uploaded media/<chat_id>/<file> (and messages.uploadMedia used
-- media/<uid>/<file>), so every photo/video/file/voice upload was denied
-- (media bucket held 0 objects; messages held only kind='text'). The client
-- now uploads media/<chat_id>/<uid>/<file>. This migration only adds the
-- server pieces the client cannot fix alone:
--   * messages.kind check gains 'custom_emoji' (client also normalises it
--     to 'sticker' pre-migration, media.kind keeps custom_emoji),
--   * media read also allowed when the object is referenced by a message
--     in a chat the viewer can read (forwards / saved GIF / sticker reuse
--     across chats; previously the recipient of a forward could not
--     download media whose first folder was the original chat),
--   * personal media folders media/<uid>/themes|wallpapers/<file>
--     (theme/wallpaper upload used that shape and was always denied).
--
-- Official-representative verification (the second mark Naruto asked
-- about, distinct from the blue verified badge): upstream mechanism is
-- TL user/chat bot_verification_icon (custom-emoji document shown before
-- the name) + UserFull/ChatFull bot_verification {icon, description}
-- (the profile banner row). Server flag is is_official on
-- profiles/bots (existing) and chats (added here). It no longer ORs into
-- the blue badge client-side. Banner text is Flash Team, never Telegram:
--   "This account is verified as official by the representatives of
--    Flash Team."
-- The icon is a dedicated custom-emoji item (fixed UUID below, seeded
-- inactive so it never appears in the emoji picker) reusing the existing
-- Flash lightning artwork content/gifts/legendary_lightning.tgs.
-- Owner (Naruto) verified/official/Premium stay permanent: only he may
-- remove his own (admin_set_user_flag owner_protected, unchanged).

-- ---------- chats.is_official ----------
alter table public.chats
  add column if not exists is_official boolean not null default false;

-- Nobody self-grants on insert (profiles already had this guard).
drop policy if exists chats_insert on public.chats;
create policy chats_insert on public.chats for insert to authenticated
  with check (owner_id = auth.uid() and not is_verified and not is_official);

drop policy if exists bots_insert_own on public.bots;
create policy bots_insert_own on public.bots for insert to authenticated
  with check (owner_id = auth.uid() and not is_verified and not is_official
    and not exists (select 1 from public.profiles p
                     where p.id = auth.uid() and p.is_banned));

-- Chat guard trigger: is_official joins the admin-only fields.
create or replace function public.guard_chat_privileges()
 returns trigger language plpgsql security definer
 set search_path to 'public'
as $function$
begin
  if not public.is_owner_or_admin() then
    new.is_verified := old.is_verified;
    new.is_official := old.is_official;
    new.is_scam := old.is_scam;
    new.is_fake := old.is_fake;
    new.is_closed := old.is_closed;
    if coalesce(current_setting('flash.transfer_owner', true), '') <> '1' then
      new.owner_id := old.owner_id;
    end if;
  end if;
  new.updated_at := now();
  return new;
end $function$;

-- ---------- admin flag RPCs: is_official for chats and bots ----------
create or replace function public.admin_set_chat_flag(
    p_chat uuid, p_field text, p_value boolean)
 returns jsonb language plpgsql security definer
 set search_path to 'public'
as $function$
begin
  perform public.admin_assert();
  if p_field not in ('is_verified', 'is_official', 'is_scam', 'is_fake',
                     'is_closed') then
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
 returns jsonb language plpgsql security definer
 set search_path to 'public'
as $function$
declare v_username text; v_system boolean;
begin
  perform public.admin_assert();
  if p_field not in ('is_verified', 'is_official', 'is_scam', 'is_fake',
                     'is_active') then
    raise exception 'bad_field';
  end if;
  select username, coalesce(is_system, false) into v_username, v_system
    from public.bots where id = p_bot;
  if not found then raise exception 'bot_not_found'; end if;
  -- System bot (BotFather) keeps verified + official-representative
  -- permanently, like the owner's own account.
  if (v_system or v_username = 'botfather') and (
       (p_field = 'is_active' and not coalesce(p_value, false))
       or (p_field in ('is_scam', 'is_fake') and coalesce(p_value, false))
       or (p_field in ('is_verified', 'is_official')
           and not coalesce(p_value, false))) then
    raise exception 'botfather_protected';
  end if;
  execute format('update public.bots set %I = $1 where id = $2', p_field)
    using coalesce(p_value, false), p_bot;
  perform public.admin_audit('set_bot_flag', 'bot', p_bot::text,
    jsonb_build_object('field', p_field, 'value', p_value));
  return (select to_jsonb(b) - 'webhook_secret_hash'
            from public.bots b where id = p_bot);
end $function$;

-- Owner permanent verified/official/Premium (idempotent; only the owner
-- himself may later remove them, enforced in admin_set_user_flag).
update public.profiles
   set is_verified = true, is_official = true, is_premium = true
 where role = 'owner';

-- ---------- official-representative icon (fixed UUID) ----------
-- Client: FlashBridge.OFFICIAL_ICON_UUID must match this UUID.
insert into public.sticker_packs (id, slug, title, kind, is_official,
                                  is_active, description)
values ('f1a50000-0000-4000-8000-000000000043',
        'flash-official-verification', 'Flash Official Verification',
        'custom_emoji', true, false,
        'Representative verification mark; not a picker pack.')
on conflict (id) do update
  set is_active = false, is_official = true, kind = 'custom_emoji';

insert into public.sticker_items (id, pack_id, document_id, emoji, bucket,
    path, mime_type, width, height, size_bytes, is_custom_emoji,
    is_animated, sort_order, text_color, is_free)
values ('f1a50000-0000-4000-8000-000000000044',
        'f1a50000-0000-4000-8000-000000000043',
        'flash-official-verification-mark', '⚡', 'content',
        'gifts/legendary_lightning.tgs', 'application/x-tgsticker',
        512, 512, 0, true, true, 1, false, true)
on conflict (id) do update
  set bucket = excluded.bucket, path = excluded.path,
      mime_type = excluded.mime_type, is_custom_emoji = true;

-- ---------- media: custom_emoji kind ----------
alter table public.messages drop constraint if exists messages_kind_check;
alter table public.messages add constraint messages_kind_check
  check (kind = any (array['text','photo','video','voice','video_note',
    'audio','file','sticker','custom_emoji','gif','location','contact',
    'poll','service','album']));

-- ---------- media storage read: referenced-message access ----------
drop policy if exists media_member_read on storage.objects;
create policy media_member_read on storage.objects for select
  to authenticated
  using (bucket_id = 'media' and (
    public.can_read_chat(public.safe_uuid((storage.foldername(name))[1]))
    or exists (select 1 from public.messages m
                where m.media ->> 'bucket' = 'media'
                  and m.media ->> 'path' = objects.name
                  and m.deleted_at is null
                  and public.can_read_chat(m.chat_id))));

-- ---------- personal media folders (themes / wallpapers) ----------
drop policy if exists media_personal_write on storage.objects;
create policy media_personal_write on storage.objects for insert
  to authenticated
  with check (bucket_id = 'media'
    and (storage.foldername(name))[1] = auth.uid()::text
    and (storage.foldername(name))[2] in ('themes', 'wallpapers'));

drop policy if exists media_personal_read on storage.objects;
create policy media_personal_read on storage.objects for select
  to authenticated
  using (bucket_id = 'media'
    and (storage.foldername(name))[1] = auth.uid()::text
    and (storage.foldername(name))[2] in ('themes', 'wallpapers'));

drop policy if exists media_personal_delete on storage.objects;
create policy media_personal_delete on storage.objects for delete
  to authenticated
  using (bucket_id = 'media'
    and (storage.foldername(name))[1] = auth.uid()::text
    and (storage.foldername(name))[2] in ('themes', 'wallpapers'));
