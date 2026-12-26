-- guard_message_update reverted views_count for every non-global
-- admin, so only owner/admin views ever counted. The unique-view
-- RPC sets a transaction-local flag; the guard honours only that.
create or replace function public.guard_message_update()
 returns trigger language plpgsql security definer
 set search_path to 'public'
as $function$
begin
  new.seq := old.seq;
  if not public.is_owner_or_admin() then
    new.chat_id := old.chat_id;
    new.sender_id := old.sender_id;
    new.created_at := old.created_at;
    if coalesce(current_setting('flash.views_rpc', true), '') <> '1' then
      new.views_count := old.views_count;
    end if;
  end if;
  if new.text is distinct from old.text and new.deleted_at is null then
    if coalesce(current_setting('flash.botfather_op', true), '') = '1'
       and old.sender_bot_id is not null
       and exists (select 1 from public.bots b
                    where b.id = old.sender_bot_id and b.is_system) then
      new.edited_at := old.edited_at;
    else
      new.edited_at := now();
    end if;
  end if;
  return new;
end $function$;

create or replace function public.flash_mark_views(
  p_ids uuid[], p_increment boolean default true)
returns jsonb
language plpgsql security definer set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_id uuid; v_rows int;
begin
  if v_me is null then raise exception 'not authenticated'; end if;
  if p_ids is null or array_length(p_ids,1) is null then
    return '[]'::jsonb;
  end if;
  if coalesce(p_increment,false) then
    perform set_config('flash.views_rpc', '1', true);
    for v_id in select unnest(p_ids) loop
      if exists (
        select 1 from public.messages m
        join public.chats c on c.id = m.chat_id
        where m.id = v_id and m.deleted_at is null
          and c.type in ('channel','megagroup','forum')
          and (public.is_chat_member(m.chat_id)
               or coalesce(c.is_public,false))
      ) then
        insert into public.message_views(message_id, user_id)
        values (v_id, v_me)
        on conflict (message_id, user_id) do nothing;
        get diagnostics v_rows = row_count;
        if v_rows > 0 then
          update public.messages
             set views_count = coalesce(views_count,0) + 1
           where id = v_id;
        end if;
      end if;
    end loop;
    perform set_config('flash.views_rpc', '', true);
  end if;
  return coalesce((
    select jsonb_agg(jsonb_build_object(
      'message_id', m.id,
      'views_count', coalesce(m.views_count,0),
      'forwards_count', coalesce(m.forwards_count,0)))
    from public.messages m
    where m.id = any(p_ids)
  ), '[]'::jsonb);
end $function$;
revoke all on function public.flash_mark_views(uuid[],boolean) from public, anon;
grant execute on function public.flash_mark_views(uuid[],boolean) to authenticated;
