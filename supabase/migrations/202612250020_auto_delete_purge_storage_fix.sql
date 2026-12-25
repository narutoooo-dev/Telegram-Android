-- Fix: storage.protect_delete() blocked every purge that touched
-- storage.objects, so expired rows survived cron (found by the
-- two-account simulation, 2026-12-25). Transaction-local
-- storage.allow_delete_query is Supabase's sanctioned bypass.

create or replace function public.flash_purge_expired_messages(
  p_chat uuid default null, p_limit integer default 500)
returns integer language plpgsql security definer
set search_path to 'public' as $$
declare v_ids uuid[]; v_count integer := 0;
begin
  select array_agg(id) into v_ids from (
    select id from public.messages
     where expire_at is not null and expire_at <= now()
       and (p_chat is null or chat_id = p_chat)
     order by expire_at
     limit greatest(1, least(coalesce(p_limit, 500), 5000))
  ) due;
  if v_ids is null then return 0; end if;
  -- Supabase storage protect_delete() blocks direct object deletes
  -- unless this transaction-local setting is on (verified live:
  -- without it every purge of a media message failed in cron).
  perform set_config('storage.allow_delete_query', 'true', true);
  -- Remove stored media first (message row cascade only drops the
  -- attachment rows, not the storage objects).
  delete from storage.objects o
   using public.messages m
   where m.id = any(v_ids)
     and o.bucket_id = coalesce(m.media ->> 'bucket', 'media')
     and o.name = m.media ->> 'path'
     and coalesce(m.media ->> 'path', '') <> '';
  delete from storage.objects o
   using public.messages m
   where m.id = any(v_ids)
     and o.bucket_id = coalesce(m.media ->> 'thumb_bucket',
                                m.media ->> 'bucket', 'media')
     and o.name = m.media ->> 'thumb_path'
     and coalesce(m.media ->> 'thumb_path', '') <> '';
  delete from storage.objects o
   using public.message_attachments a
   where a.message_id = any(v_ids)
     and o.bucket_id = a.bucket and o.name = a.path;
  delete from public.messages where id = any(v_ids);
  get diagnostics v_count = row_count;
  return v_count;
end $$;
