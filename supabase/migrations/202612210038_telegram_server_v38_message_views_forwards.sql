-- v38 (chat-list / sticker / channel-composer fix round, file only --
-- integrator applies): channel post counters.
--  * messages.forwards_count maintained by trigger from
--    forward_from_message_id, so TL_message.forwards (share arrow +
--    count in the original channel cell) is real, not always 0.
--    get_dialogs_full already returns last_message via to_jsonb, so the
--    new column flows to the client with no RPC change.
--  * increment_message_views(p_ids): original
--    messages.getMessagesViews(increment=true) path. Security definer
--    because a channel subscriber cannot UPDATE the owner's post row
--    under RLS; only members of the post's chat may increment, and
--    only channel/megagroup posts count views.
-- No data is deleted; backfill only recomputes the new counter.

alter table public.messages
  add column if not exists forwards_count bigint not null default 0;

update public.messages m
   set forwards_count = (
         select count(*) from public.messages f
          where f.forward_from_message_id = m.id
            and f.deleted_at is null)
 where m.forwards_count is distinct from (
         select count(*) from public.messages f
          where f.forward_from_message_id = m.id
            and f.deleted_at is null);

create or replace function public.bump_forwards_count()
returns trigger
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  if tg_op = 'INSERT' and new.forward_from_message_id is not null then
    update public.messages
       set forwards_count = forwards_count + 1
     where id = new.forward_from_message_id;
  elsif tg_op = 'UPDATE'
        and old.forward_from_message_id is not null
        and old.deleted_at is null and new.deleted_at is not null then
    update public.messages
       set forwards_count = greatest(forwards_count - 1, 0)
     where id = old.forward_from_message_id;
  end if;
  return coalesce(new, old);
end
$function$;

drop trigger if exists messages_forwards_count on public.messages;
create trigger messages_forwards_count
  after insert or update of deleted_at on public.messages
  for each row execute function public.bump_forwards_count();

create or replace function public.increment_message_views(p_ids uuid[])
returns void
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  if auth.uid() is null then
    raise exception 'not authenticated';
  end if;
  update public.messages m
     set views_count = coalesce(m.views_count, 0) + 1
    from public.chats c
   where m.id = any (p_ids)
     and c.id = m.chat_id
     and c.type in ('channel', 'megagroup', 'forum')
     and m.deleted_at is null
     and public.is_chat_member(m.chat_id);
end
$function$;

revoke all on function public.increment_message_views(uuid[])
  from public, anon;
grant execute on function public.increment_message_views(uuid[])
  to authenticated;
