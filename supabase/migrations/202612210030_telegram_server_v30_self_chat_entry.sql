-- v30: Saved Messages (renumbered from staged v29 in merge; SQL unchanged). (self chat) + entry-path dialog hygiene.

-- Columns first: get_dialogs_full below references is_unread_marked and
-- SQL function bodies are validated at creation time.
alter table public.chats
  add column if not exists signatures boolean not null default false;
alter table public.chat_members
  add column if not exists is_unread_marked boolean not null default false;
-- Project: Telegram own server (iupoiaczrjmuuiqawziy) ONLY.
--
-- Root cause of the red failed Saved Messages send: the client resolves
-- TL_inputPeerSelf through create_direct_chat(p_other = me), and this
-- function raised 'invalid direct chat peer' for p_other = auth.uid().
-- Saved Messages is a one-member direct chat owned by the user; allow
-- exactly that, reusing the existing one, never matching a bot chat
-- (bot_id set, also one member) or a normal direct chat (other member).
create or replace function public.create_direct_chat(p_other uuid)
returns uuid language plpgsql security definer set search_path = public as $$
declare v_chat uuid;
begin
  if auth.uid() is null or p_other is null then
    raise exception 'invalid direct chat peer';
  end if;
  if p_other = auth.uid() then
    select c.id into v_chat from public.chats c
     where c.type = 'direct'
       and c.bot_id is null
       and exists (select 1 from public.chat_members m
                    where m.chat_id = c.id and m.user_id = auth.uid())
       and not exists (select 1 from public.chat_members m
                        where m.chat_id = c.id and m.user_id <> auth.uid())
     order by c.created_at asc
     limit 1;
    if v_chat is not null then return v_chat; end if;
    insert into public.chats(type, owner_id) values ('direct', auth.uid())
      returning id into v_chat;
    insert into public.chat_members(chat_id, user_id, role)
      values (v_chat, auth.uid(), 'member');
    return v_chat;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = p_other and blocked_id = auth.uid()) then
    raise exception 'blocked';
  end if;
  select c.id into v_chat from public.chats c
   where c.type = 'direct'
     and c.bot_id is null
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = auth.uid())
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = p_other)
   order by c.created_at asc
   limit 1;
  if v_chat is not null then return v_chat; end if;
  insert into public.chats(type, owner_id) values ('direct', auth.uid())
    returning id into v_chat;
  insert into public.chat_members(chat_id, user_id, role) values
    (v_chat, auth.uid(), 'member'), (v_chat, p_other, 'member');
  return v_chat;
end $$;

revoke all on function public.create_direct_chat(uuid) from public, anon;
grant execute on function public.create_direct_chat(uuid) to authenticated;

-- Opening a contact/bot/Saved chat resolves (creates) the direct chat row
-- before any message exists. The original chat list must not gain an
-- empty dialog for merely looking at a chat: hide direct chats with no
-- message, no draft and no pin. Groups/channels always show (creation is
-- an explicit act). Everything else is byte-for-byte the v19 definition.
create or replace function public.get_dialogs_full()
returns jsonb
language sql
stable security definer
set search_path to 'public'
as $function$
  select coalesce(jsonb_agg(d order by d->>'is_pinned' desc, d->>'last_message_at' desc nulls last), '[]'::jsonb)
  from (
    select jsonb_build_object(
      'chat', to_jsonb(c),
      'members', coalesce((select jsonb_agg(jsonb_build_object(
          'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
          'is_muted', m.is_muted, 'is_pinned', m.is_pinned, 'is_archived', m.is_archived,
          'folder_id', m.folder_id, 'draft_text', m.draft_text,
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id=m.user_id)))
        from public.chat_members m where m.chat_id=c.id), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id=c.id and lm.deleted_at is null
        order by lm.created_at desc limit 1),
      'unread_count', (select count(*) from public.messages m
        where m.chat_id=c.id and m.sender_id<>auth.uid() and m.deleted_at is null
          and (cm.last_read_at is null or m.created_at>cm.last_read_at)),
      'is_pinned', cm.is_pinned, 'is_archived', cm.is_archived, 'is_muted', cm.is_muted,
      'folder_id', cm.folder_id, 'draft_text', cm.draft_text,
      'is_unread_marked', cm.is_unread_marked,
      'last_message_at', c.last_message_at
    ) as d
    from public.chat_members cm
    join public.chats c on c.id=cm.chat_id
    where cm.user_id=auth.uid()
      and (c.type <> 'direct'
           or cm.is_pinned
           or coalesce(cm.draft_text, '') <> ''
           or exists (select 1 from public.messages m
                       where m.chat_id = c.id and m.deleted_at is null))
  ) s
$function$;

revoke all on function public.get_dialogs_full() from public, anon;
grant execute on function public.get_dialogs_full() to authenticated;

-- Creation flows: supergroup/forum are real types, not silently stored as
-- basic groups. Widen the type check and store the requested type.
alter table public.chats drop constraint if exists chats_type_check;
alter table public.chats add constraint chats_type_check
  check (type = any (array['direct','group','channel','megagroup','forum']));

create or replace function public.create_chat_with_members(
  p_type text, p_title text, p_about text default ''::text,
  p_username text default null::text, p_is_public boolean default false,
  p_members uuid[] default '{}'::uuid[], p_ttl_period integer default null::integer)
returns chats language plpgsql security definer set search_path = public as $$
declare v_chat public.chats; v_member uuid;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  if p_type not in ('group','channel','megagroup','forum') then
    raise exception 'chat_type_invalid';
  end if;
  if exists(select 1 from public.profiles where id=auth.uid() and is_banned) then
    raise exception 'banned';
  end if;
  insert into public.chats(type,title,description,username,is_public,owner_id,ttl_period)
  values(p_type,
         coalesce(nullif(btrim(p_title),''),'Chat'), coalesce(p_about,''),
         nullif(p_username,''), coalesce(p_is_public,false), auth.uid(), p_ttl_period)
  returning * into v_chat;
  insert into public.chat_members(chat_id,user_id,role)
  values(v_chat.id,auth.uid(),'owner') on conflict do nothing;
  if p_members is not null then
    foreach v_member in array p_members loop
      if v_member <> auth.uid()
         and exists(select 1 from public.profiles where id=v_member) then
        insert into public.chat_members(chat_id,user_id,role)
        values(v_chat.id,v_member,
               case when p_type='channel' then 'subscriber' else 'member' end)
        on conflict do nothing;
      end if;
    end loop;
  end if;
  return v_chat;
end $$;

revoke all on function public.create_chat_with_members(text,text,text,text,boolean,uuid[],integer) from public, anon;
grant execute on function public.create_chat_with_members(text,text,text,text,boolean,uuid[],integer) to authenticated;

-- Channel signatures toggle + dialog unread mark (client already writes
-- is_unread_marked; the column did not exist, so mark-unread always failed).

-- Sticker pack creation from the original screens: owners write their own
-- packs (read policy already exists; items write policy already checks
-- pack ownership).
drop policy if exists sticker_packs_insert_own on public.sticker_packs;
create policy sticker_packs_insert_own on public.sticker_packs
  for insert to authenticated
  with check (owner_id = auth.uid());
drop policy if exists sticker_packs_update_own on public.sticker_packs;
create policy sticker_packs_update_own on public.sticker_packs
  for update to authenticated
  using (owner_id = auth.uid() or public.is_owner_or_admin())
  with check (owner_id = auth.uid() or public.is_owner_or_admin());
drop policy if exists sticker_packs_delete_own on public.sticker_packs;
create policy sticker_packs_delete_own on public.sticker_packs
  for delete to authenticated
  using (owner_id = auth.uid() or public.is_owner_or_admin());
