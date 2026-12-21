-- v38: group/channel profile photo (set / replace / remove).
-- Telegram Supabase project iupoiaczrjmuuiqawziy ONLY. NOT applied by the
-- staging agent; apply as a named migration.
--
-- Root cause this completes: the avatars bucket write policy
-- (avatars_write_own) requires the first storage folder to be the
-- uploader's own uid, but the client uploaded chat photos under
-- "<chatId>/...", so Storage denied every group/channel photo upload
-- (at creation and in edit) while user photos under "<uid>/..." worked.
-- The client now uploads to "<uid>/chat-<chatId>/<uuid>.<ext>".
--
-- Remaining server gap: chats_update RLS only allows the chat owner (or
-- a platform owner/admin), so a chat admin with the original
-- change_info right could upload but never save avatar_url, and the
-- denied PATCH returned 200 with zero rows (silent no-op). Instead of
-- widening chats_update to every column, this adds a narrow RPC that
-- only touches avatar_url, only for owner / admin-with-change_info,
-- and only for a path the caller just uploaded for this chat (or the
-- current path, for the original "reuse previous photo" picker, or
-- null to remove).

create or replace function public.can_change_chat_info(p_chat uuid)
returns boolean
language sql
stable security definer
set search_path to 'public'
as $function$
  select auth.uid() is not null and (
    public.is_owner_or_admin()
    or exists (select 1 from public.chats c
               where c.id = p_chat and c.owner_id = auth.uid())
    or exists (select 1 from public.chat_members m
               where m.chat_id = p_chat
                 and m.user_id = auth.uid()
                 and (m.role = 'owner'
                      or (m.role = 'admin'
                          and coalesce(
                                (m.admin_rights ->> 'change_info')::boolean,
                                true))))
  );
$function$;

revoke all on function public.can_change_chat_info(uuid) from public, anon;
grant execute on function public.can_change_chat_info(uuid) to authenticated;

create or replace function public.set_chat_photo(p_chat uuid,
                                                 p_avatar_url text)
returns setof public.chats
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_current text;
begin
  if auth.uid() is null then
    raise exception 'CHAT_ADMIN_REQUIRED' using errcode = '42501';
  end if;
  select c.avatar_url into v_current
    from public.chats c where c.id = p_chat;
  if not found then
    raise exception 'CHAT_ID_INVALID' using errcode = 'P0002';
  end if;
  if not public.can_change_chat_info(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED' using errcode = '42501';
  end if;
  -- Path must be the caller's own upload for this chat, the photo
  -- already set (reuse), or null (remove). Anything else would let an
  -- admin point the avatar at another user's storage object.
  if p_avatar_url is not null
     and p_avatar_url is distinct from v_current
     and p_avatar_url not like
         auth.uid()::text || '/chat-' || p_chat::text || '/%' then
    raise exception 'PHOTO_INVALID' using errcode = '22023';
  end if;
  return query
    update public.chats c
       set avatar_url = p_avatar_url,
           updated_at = now()
     where c.id = p_chat
    returning c.*;
end;
$function$;

revoke all on function public.set_chat_photo(uuid, text) from public, anon;
grant execute on function public.set_chat_photo(uuid, text) to authenticated;

-- No storage policy change needed: uploads stay in the uploader's own
-- folder (avatars_write_own / avatars_delete_own already cover the new
-- "<uid>/chat-<chatId>/..." path, including cleanup of the replaced or
-- denied upload). chats is already in the supabase_realtime
-- publication, so other members reload dialogs on avatar_url change.
