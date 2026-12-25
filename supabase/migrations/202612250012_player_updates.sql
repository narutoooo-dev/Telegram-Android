-- Player + updates root fixes (2026-12-25).
-- 1) Profile song playback for other viewers: flash_saved_music
--    already privacy-gates the list, but storage.objects only let
--    members of the original chat read the file, so a visible
--    profile song could never play for anyone else.
-- 2) Music counts / effective kind include songs stored as
--    generic files (kind=file, audio mime), never voice notes.
-- 3) saved_music joins realtime (own rows via existing RLS).

create or replace function public.can_read_saved_music_object(p_name text)
returns boolean
language sql
stable
security definer
set search_path to 'public'
as $$
  select exists (
    select 1
    from public.saved_music sm
    left join public.user_settings us on us.user_id = sm.owner_id
    where sm.media->>'bucket' = 'media'
      and sm.media->>'path' = p_name
      and auth.uid() is not null
      and case
        when sm.owner_id = auth.uid() then true
        when coalesce(
               us.privacy->'saved_music_exceptions'->'disallow',
               '[]'::jsonb) @> to_jsonb(auth.uid()::text)
          then false
        when coalesce(
               us.privacy->'saved_music_exceptions'->'allow',
               '[]'::jsonb) @> to_jsonb(auth.uid()::text)
          then true
        when coalesce(us.privacy->>'saved_music', 'everyone')
             = 'everyone' then true
        when coalesce(us.privacy->>'saved_music', 'everyone')
             = 'contacts'
          then exists (
            select 1 from public.contacts c
            where c.owner_id = sm.owner_id
              and c.contact_id = auth.uid())
        else false
      end
  );
$$;

drop policy if exists media_saved_music_read on storage.objects;
create policy media_saved_music_read
  on storage.objects
  for select
  to authenticated
  using (
    bucket_id = 'media'
    and public.can_read_saved_music_object(name)
  );

create or replace function public.flash_effective_media_kind(p_kind text, p_media jsonb)
returns text
language sql
immutable
set search_path to 'public'
as $$
  select case
    when coalesce(p_media->>'mime', p_media->>'mime_type', '')
         in ('application/x-tgsticker','application/x-tgsdice')
      then case when coalesce(p_media->>'kind', p_kind) = 'custom_emoji'
                then 'custom_emoji' else 'sticker' end
    when coalesce(p_media->>'mime','') = 'image/gif'
      then case when coalesce(p_media->>'kind', p_kind)
                     in ('sticker','custom_emoji')
                then coalesce(p_media->>'kind', p_kind) else 'gif' end
    when coalesce(p_media->>'mime','') in ('video/webm','image/webp')
         and (coalesce(p_media->>'kind', p_kind)
              in ('sticker','custom_emoji')
              or (coalesce(p_media->>'emoji','') <> ''
                  and (p_media ? 'stickerset_id'
                       or p_media ? 'stickerset_short_name')))
      then case when coalesce(p_media->>'kind', p_kind) = 'custom_emoji'
                then 'custom_emoji' else 'sticker' end
    when coalesce(p_media->>'kind', p_kind)
         in ('sticker','custom_emoji','gif')
      then coalesce(p_media->>'kind', p_kind)
    when coalesce(p_media->>'kind', p_kind) = 'audio'
         or (p_kind = 'file'
             and coalesce(p_media->>'mime','') like 'audio/%')
      then 'audio'
    else coalesce(p_kind, 'text')
  end
$$;

create or replace function public.flash_chat_media_counts(p_chat uuid)
returns jsonb
language sql
stable security definer
set search_path to 'public'
as $$
  select case when visible then jsonb_build_object(
      'photo_video', coalesce(sum(case
        when public.flash_effective_media_kind(kind, media)
             in ('photo','video') then 1 else 0 end), 0),
      'files', coalesce(sum(case
        when public.flash_effective_media_kind(kind, media) = 'file'
        then 1 else 0 end), 0),
      'voice', coalesce(sum(case when kind in ('voice','video_note')
                                      then 1 else 0 end), 0),
      'links', coalesce(sum(case when text ilike '%http%'
                                      then 1 else 0 end), 0),
      'audio', coalesce(sum(case
        when public.flash_effective_media_kind(kind, media) = 'audio'
        then 1 else 0 end), 0),
      'gif', coalesce(sum(case
        when public.flash_effective_media_kind(kind, media) = 'gif'
        then 1 else 0 end), 0),
      'poll', coalesce(sum(case when kind = 'poll' then 1 else 0 end), 0))
    else null end
  from (
    select exists (
      select 1 from public.chats c
      left join public.chat_members m
        on m.chat_id = c.id and m.user_id = auth.uid()
      where c.id = p_chat and auth.uid() is not null
        and ((m.user_id is not null and m.role <> 'banned')
             or c.is_public
             or exists (select 1 from public.profiles p
                         where p.id = auth.uid()
                           and p.role in ('owner','admin')))
    ) as visible
  ) v
  left join public.messages msg
    on msg.chat_id = p_chat and msg.deleted_at is null
   and (msg.scheduled_at is null or msg.scheduled_at <= now())
   and not exists (
     select 1 from public.message_deletions md
      where md.message_id = msg.id and md.user_id = auth.uid())
  group by visible;
$$;

do $$
begin
  if not exists (
    select 1 from pg_publication_tables
    where pubname = 'supabase_realtime'
      and schemaname = 'public'
      and tablename = 'saved_music'
  ) then
    alter publication supabase_realtime add table public.saved_music;
  end if;
end
$$;
