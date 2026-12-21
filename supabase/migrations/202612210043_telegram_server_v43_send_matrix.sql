-- v43 send matrix (Naruto 2026-12-21: checklist + poll would not send).
-- Root causes fixed here:
--   * messages_kind_check rejected todo/dice/custom_emoji/game/invoice/
--     story/webpage/paid_media, so those inserts died server-side even
--     when the client built them.
--   * send_message had two overloads and no entities/scheduled/forward
--     parameters: scheduled messages were inserted as immediate, forward
--     columns and entities were dropped. One canonical function now.
--   * Poll voting was client-side delete+insert under RLS: retract and
--     multiple-choice failed, change-vote stacked, ordinary creators
--     could not close their own poll (polls UPDATE is admin-only), and
--     add/delete answer had no server path. Atomic RPCs now.
--   * Checklist had no server path at all: toggle/append need to update
--     another member's message row, impossible under messages UPDATE RLS.
--   * Future scheduled rows were readable by every chat member, counted
--     as dialog last message/unread, and fired bot/business triggers
--     immediately.
-- Client keeps a pre-v43 fallback (legacy kind mapping + RLS vote path),
-- so this migration can land before or after the matching build.
-- Coordinator: renumber if another v43 lands first. Do not apply twice
-- without checking (statements are idempotent where practical).

-- ---------- 1. message kinds ----------
alter table public.messages drop constraint if exists messages_kind_check;
alter table public.messages add constraint messages_kind_check check (
  kind in ('text','photo','video','voice','video_note','audio','file',
           'sticker','gif','location','contact','poll','service','album',
           'todo','dice','custom_emoji','game','invoice','story',
           'webpage','paid_media'));

-- ---------- 2. poll columns the client already sends in media ----------
alter table public.polls
  add column if not exists open_answers boolean not null default false,
  add column if not exists revoting_disabled boolean not null default false,
  add column if not exists shuffle_answers boolean not null default false,
  add column if not exists hide_results_until_close boolean not null default false,
  add column if not exists subscribers_only boolean not null default false,
  add column if not exists correct_options jsonb not null default '[]'::jsonb,
  add column if not exists option_authors jsonb not null default '[]'::jsonb;

update public.polls p
   set open_answers = coalesce((m.media->>'open_answers')::boolean, false),
       revoting_disabled = coalesce((m.media->>'revoting_disabled')::boolean, false),
       shuffle_answers = coalesce((m.media->>'shuffle_answers')::boolean, false),
       hide_results_until_close = coalesce((m.media->>'hide_results_until_close')::boolean, false),
       subscribers_only = coalesce((m.media->>'subscribers_only')::boolean, false),
       correct_options = coalesce(m.media->'correct_options', '[]'::jsonb)
  from public.messages m
 where m.id = p.message_id;

-- ---------- 3. one canonical send_message ----------
drop function if exists public.send_message(uuid, text, text, jsonb, uuid, uuid, text);
drop function if exists public.send_message(uuid, text, text, jsonb, uuid, uuid, text, uuid, integer, boolean, text);

create or replace function public.send_message(
  p_chat uuid,
  p_text text default '',
  p_kind text default 'text',
  p_media jsonb default '{}'::jsonb,
  p_reply_to uuid default null,
  p_thread_root uuid default null,
  p_client_msg_id text default null,
  p_reply_to_story uuid default null,
  p_ttl_seconds integer default null,
  p_silent boolean default false,
  p_grouped_id text default null,
  p_entities jsonb default '[]'::jsonb,
  p_scheduled_at timestamptz default null,
  p_forward_from_message uuid default null,
  p_forward_from_chat uuid default null)
returns public.messages
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_type text;
  v_row public.messages;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  if exists (select 1 from public.profiles
              where id = v_uid and is_banned) then
    raise exception 'banned';
  end if;
  select type into v_type from public.chats where id = p_chat;
  if v_type is null then raise exception 'chat not found'; end if;
  if not public.is_chat_member(p_chat) then
    raise exception 'not a member';
  end if;
  if v_type = 'channel' and not public.is_chat_admin(p_chat) then
    raise exception 'channel admins only';
  end if;
  if p_reply_to_story is not null
     and not public.can_view_story(p_reply_to_story) then
    raise exception 'story_not_visible';
  end if;
  insert into public.messages
    (chat_id, sender_id, text, kind, media, entities, reply_to_id,
     thread_root_id, reply_to_story_id, ttl_seconds, silent, grouped_id,
     client_msg_id, scheduled_at, forward_from_message_id,
     forward_from_chat_id)
  values
    (p_chat, v_uid, coalesce(p_text, ''), coalesce(p_kind, 'text'),
     coalesce(p_media, '{}'::jsonb), coalesce(p_entities, '[]'::jsonb),
     p_reply_to, p_thread_root, p_reply_to_story, p_ttl_seconds,
     coalesce(p_silent, false), p_grouped_id, p_client_msg_id,
     p_scheduled_at, p_forward_from_message, p_forward_from_chat)
  on conflict (chat_id, sender_id, client_msg_id)
    where client_msg_id is not null
  do update set text = excluded.text
  returning * into v_row;
  return v_row;
end $fn$;
revoke all on function public.send_message(uuid,text,text,jsonb,uuid,uuid,text,uuid,integer,boolean,text,jsonb,timestamptz,uuid,uuid) from public, anon;
grant execute on function public.send_message(uuid,text,text,jsonb,uuid,uuid,text,uuid,integer,boolean,text,jsonb,timestamptz,uuid,uuid) to authenticated;

-- ---------- 4. poll voting / answers / close ----------
create or replace function public.cast_poll_vote(
  p_message uuid, p_options jsonb)
returns public.polls
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_poll public.polls;
  v_msg public.messages;
  v_opts int[];
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  select * into v_msg from public.messages where id = p_message;
  if not found or v_msg.deleted_at is not null then
    raise exception 'message not found';
  end if;
  if not public.can_read_chat(v_msg.chat_id) then
    raise exception 'not a member';
  end if;
  select * into v_poll from public.polls where message_id = p_message
    for update;
  if not found then raise exception 'poll not found'; end if;
  if v_poll.is_closed
     or (v_poll.closes_at is not null and v_poll.closes_at <= now()) then
    raise exception 'POLL_CLOSED';
  end if;
  select coalesce(array_agg(distinct (value)::int), '{}')
    into v_opts
    from jsonb_array_elements_text(coalesce(p_options, '[]'::jsonb));
  if exists (select 1 from unnest(v_opts) o
              where o < 0 or o >= jsonb_array_length(v_poll.options)) then
    raise exception 'POLL_OPTION_INVALID';
  end if;
  if not v_poll.allows_multiple and coalesce(array_length(v_opts, 1), 0) > 1 then
    raise exception 'POLL_MULTIPLE_NOT_ALLOWED';
  end if;
  if v_poll.revoting_disabled and exists (
      select 1 from public.poll_votes
       where poll_id = v_poll.id and user_id = v_uid) then
    raise exception 'POLL_REVOTE_DISABLED';
  end if;
  if v_poll.subscribers_only and not public.is_chat_member(v_msg.chat_id) then
    raise exception 'POLL_SUBSCRIBERS_ONLY';
  end if;
  delete from public.poll_votes
   where poll_id = v_poll.id and user_id = v_uid;
  insert into public.poll_votes (poll_id, user_id, option_index)
  select v_poll.id, v_uid, o from unnest(v_opts) o;
  return v_poll;
end $fn$;

create or replace function public.add_poll_answer(
  p_message uuid, p_text text, p_media jsonb default null)
returns public.polls
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_poll public.polls;
  v_msg public.messages;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  if p_text is null or btrim(p_text) = '' then
    raise exception 'POLL_ANSWER_INVALID';
  end if;
  select * into v_msg from public.messages where id = p_message;
  if not found or not public.can_read_chat(v_msg.chat_id) then
    raise exception 'not a member';
  end if;
  select * into v_poll from public.polls where message_id = p_message
    for update;
  if not found then raise exception 'poll not found'; end if;
  if not v_poll.open_answers then raise exception 'POLL_NOT_OPEN'; end if;
  if v_poll.is_closed
     or (v_poll.closes_at is not null and v_poll.closes_at <= now()) then
    raise exception 'POLL_CLOSED';
  end if;
  if jsonb_array_length(v_poll.options) >= 10 then
    raise exception 'POLL_ANSWERS_TOO_MANY';
  end if;
  update public.polls
     set options = options || to_jsonb(p_text),
         option_authors = option_authors || to_jsonb(v_uid::text)
   where id = v_poll.id
   returning * into v_poll;
  update public.messages
     set media = jsonb_set(
           jsonb_set(media, '{options}',
                     coalesce(media->'options', '[]'::jsonb)
                       || to_jsonb(p_text)),
           '{option_media}',
           coalesce(media->'option_media', '[]'::jsonb)
             || coalesce(p_media, 'null'::jsonb))
   where id = p_message;
  return v_poll;
end $fn$;

create or replace function public.delete_poll_answer(
  p_message uuid, p_option integer)
returns public.polls
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_poll public.polls;
  v_msg public.messages;
  v_author text;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  select * into v_msg from public.messages where id = p_message;
  if not found then raise exception 'message not found'; end if;
  select * into v_poll from public.polls where message_id = p_message
    for update;
  if not found then raise exception 'poll not found'; end if;
  v_author := v_poll.option_authors ->> p_option;
  if v_msg.sender_id <> v_uid and v_author is distinct from v_uid::text
     and not public.is_chat_admin(v_msg.chat_id)
     and not public.is_owner_or_admin() then
    raise exception 'not allowed';
  end if;
  if p_option < 0 or p_option >= jsonb_array_length(v_poll.options) then
    raise exception 'POLL_OPTION_INVALID';
  end if;
  if jsonb_array_length(v_poll.options) <= 2 then
    raise exception 'POLL_ANSWERS_TOO_FEW';
  end if;
  delete from public.poll_votes
   where poll_id = v_poll.id and option_index = p_option;
  update public.poll_votes
     set option_index = option_index - 1
   where poll_id = v_poll.id and option_index > p_option;
  update public.polls
     set options = options - p_option,
         option_authors = option_authors - p_option,
         correct_options = coalesce((
           select jsonb_agg(case when (c)::int > p_option
                                 then (c)::int - 1 else (c)::int end)
             from jsonb_array_elements_text(correct_options) c
            where (c)::int <> p_option), '[]'::jsonb),
         correct_option = case
           when correct_option = p_option then null
           when correct_option > p_option then correct_option - 1
           else correct_option end
   where id = v_poll.id
   returning * into v_poll;
  update public.messages
     set media = jsonb_set(
           jsonb_set(media, '{options}',
                     coalesce(media->'options', '[]'::jsonb) - p_option),
           '{option_media}',
           coalesce(media->'option_media', '[]'::jsonb) - p_option)
   where id = p_message;
  return v_poll;
end $fn$;

create or replace function public.close_poll(p_message uuid)
returns public.polls
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_poll public.polls;
  v_msg public.messages;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  select * into v_msg from public.messages where id = p_message;
  if not found then raise exception 'message not found'; end if;
  if v_msg.sender_id <> v_uid
     and not public.is_chat_admin(v_msg.chat_id)
     and not public.is_owner_or_admin() then
    raise exception 'not allowed';
  end if;
  update public.polls set is_closed = true
   where message_id = p_message returning * into v_poll;
  if not found then raise exception 'poll not found'; end if;
  update public.messages
     set media = jsonb_set(media, '{is_closed}', 'true'::jsonb)
   where id = p_message;
  return v_poll;
end $fn$;

-- ---------- 5. checklist toggle / append ----------
create or replace function public.toggle_todo(
  p_message uuid, p_item integer, p_completed boolean)
returns public.messages
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_msg public.messages;
  v_items jsonb;
  v_completions jsonb;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  select * into v_msg from public.messages where id = p_message
    for update;
  if not found or v_msg.deleted_at is not null then
    raise exception 'message not found';
  end if;
  if coalesce(v_msg.media->>'kind', v_msg.kind) <> 'todo' then
    raise exception 'not a checklist';
  end if;
  if not public.can_read_chat(v_msg.chat_id) then
    raise exception 'not a member';
  end if;
  if v_msg.sender_id <> v_uid
     and not coalesce((v_msg.media->>'others_can_complete')::boolean,
                      false) then
    raise exception 'TODO_COMPLETE_NOT_ALLOWED';
  end if;
  v_items := coalesce(v_msg.media->'items', '[]'::jsonb);
  if not exists (select 1 from jsonb_array_elements(v_items) i
                  where (i->>'id')::int = p_item) then
    raise exception 'TODO_ITEM_INVALID';
  end if;
  select coalesce(jsonb_agg(c), '[]'::jsonb) into v_completions
    from jsonb_array_elements(
           coalesce(v_msg.media->'completions', '[]'::jsonb)) c
   where (c->>'id')::int <> p_item;
  if p_completed then
    v_completions := v_completions || jsonb_build_object(
      'id', p_item, 'completed_by', v_uid::text,
      'date', extract(epoch from now())::bigint);
  end if;
  update public.messages
     set media = jsonb_set(media, '{completions}', v_completions)
   where id = p_message
   returning * into v_msg;
  return v_msg;
end $fn$;

create or replace function public.append_todo(
  p_message uuid, p_items jsonb)
returns public.messages
language plpgsql security definer set search_path = public
as $fn$
declare
  v_uid uuid := auth.uid();
  v_msg public.messages;
  v_items jsonb;
  v_next int;
  v_item jsonb;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  select * into v_msg from public.messages where id = p_message
    for update;
  if not found or v_msg.deleted_at is not null then
    raise exception 'message not found';
  end if;
  if coalesce(v_msg.media->>'kind', v_msg.kind) <> 'todo' then
    raise exception 'not a checklist';
  end if;
  if not public.can_read_chat(v_msg.chat_id) then
    raise exception 'not a member';
  end if;
  if v_msg.sender_id <> v_uid
     and not coalesce((v_msg.media->>'others_can_append')::boolean,
                      false) then
    raise exception 'TODO_APPEND_NOT_ALLOWED';
  end if;
  v_items := coalesce(v_msg.media->'items', '[]'::jsonb);
  select coalesce(max((i->>'id')::int), 0) + 1 into v_next
    from jsonb_array_elements(v_items) i;
  for v_item in select * from jsonb_array_elements(
                  coalesce(p_items, '[]'::jsonb)) loop
    if coalesce(btrim(v_item->>'title'), '') = '' then continue; end if;
    v_items := v_items || jsonb_build_object(
      'id', v_next, 'title', v_item->>'title',
      'entities', coalesce(v_item->'entities', '[]'::jsonb));
    v_next := v_next + 1;
  end loop;
  if jsonb_array_length(v_items) > 30 then
    raise exception 'TODO_ITEMS_TOO_MANY';
  end if;
  update public.messages
     set media = jsonb_set(media, '{items}', v_items)
   where id = p_message
   returning * into v_msg;
  return v_msg;
end $fn$;

revoke all on function public.cast_poll_vote(uuid, jsonb) from public, anon;
revoke all on function public.add_poll_answer(uuid, text, jsonb) from public, anon;
revoke all on function public.delete_poll_answer(uuid, integer) from public, anon;
revoke all on function public.close_poll(uuid) from public, anon;
revoke all on function public.toggle_todo(uuid, integer, boolean) from public, anon;
revoke all on function public.append_todo(uuid, jsonb) from public, anon;
grant execute on function public.cast_poll_vote(uuid, jsonb) to authenticated;
grant execute on function public.add_poll_answer(uuid, text, jsonb) to authenticated;
grant execute on function public.delete_poll_answer(uuid, integer) to authenticated;
grant execute on function public.close_poll(uuid) to authenticated;
grant execute on function public.toggle_todo(uuid, integer, boolean) to authenticated;
grant execute on function public.append_todo(uuid, jsonb) to authenticated;

-- ---------- 6. scheduled visibility ----------
-- Future scheduled rows: only the sender (and owner) may read them.
drop policy if exists messages_read on public.messages;
create policy messages_read on public.messages for select using (
  ((scheduled_at is null or scheduled_at <= now()
    or sender_id = auth.uid() or is_owner())
   and ((sender_id = auth.uid()) or is_chat_member(chat_id) or is_owner()
        or (exists (select 1 from chats c
                     where c.id = messages.chat_id and c.is_public
                       and c.type = 'channel'))
        or (is_owner_or_admin() and exists (
              select 1 from reports r
               where r.target_message_id = messages.id)))));

drop policy if exists polls_read on public.polls;
create policy polls_read on public.polls for select using (
  can_read_chat(chat_id)
  and exists (select 1 from public.messages m
               where m.id = polls.message_id
                 and (m.scheduled_at is null or m.scheduled_at <= now()
                      or m.sender_id = auth.uid())));

-- Bot/business/BotFather/forwards/last-message triggers must not fire
-- for a future scheduled row. Inject an early return into the existing
-- trigger functions (idempotent: skipped when already present).
do $do$
declare
  v_name text;
  v_def text;
begin
  foreach v_name in array array[
      'enqueue_bot_update','enqueue_group_bot_updates',
      'business_auto_reply','botfather_on_message',
      'touch_chat_last_message','increment_forwards_count'] loop
    select pg_get_functiondef(oid) into v_def
      from pg_proc
     where pronamespace = 'public'::regnamespace and proname = v_name
     limit 1;
    if v_def is null or position('scheduled_at > now()' in v_def) > 0 then
      continue;
    end if;
    v_def := regexp_replace(v_def, '\mbegin\M',
      'begin if new.scheduled_at is not null and new.scheduled_at > now() then return new; end if;',
      'i');
    execute v_def;
  end loop;
end $do$;

-- Dialogs: future scheduled rows are not last message / unread / activity.
-- (Exact live definition with scheduled filters added; nothing else moves.)
create or replace function public.get_dialogs_full()
returns jsonb
language sql stable security definer set search_path = public
as $fn$
  select coalesce(
           jsonb_agg(d order by (d->>'is_pinned')::boolean desc,
                                d->>'last_message_at' desc nulls last),
           '[]'::jsonb)
  from (
    select jsonb_build_object(
      'chat', to_jsonb(c),
      'members', coalesce((select jsonb_agg(jsonb_build_object(
          'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
          'is_muted', m.is_muted, 'is_pinned', m.is_pinned,
          'is_archived', m.is_archived,
          'folder_id', m.folder_id, 'draft_text', m.draft_text,
          'custom_title', m.custom_title,
          'admin_rights', coalesce(m.admin_rights, '{}'::jsonb),
          'banned_rights', coalesce(m.banned_rights, '{}'::jsonb),
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id = m.user_id)))
        from public.chat_members m where m.chat_id = c.id), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id = c.id and lm.deleted_at is null
          and (lm.scheduled_at is null or lm.scheduled_at <= now())
        order by lm.seq desc limit 1),
      'unread_count', (select count(*) from public.messages m
        where m.chat_id = c.id and m.sender_id <> auth.uid()
          and m.deleted_at is null
          and (m.scheduled_at is null or m.scheduled_at <= now())
          and (cm.last_read_at is null or m.created_at > cm.last_read_at)),
      'is_pinned', cm.is_pinned, 'is_archived', cm.is_archived,
      'is_muted', cm.is_muted,
      'folder_id', cm.folder_id, 'draft_text', cm.draft_text,
      'is_unread_marked', cm.is_unread_marked,
      'last_read_message_id', cm.last_read_message_id,
      'last_read_seq', (select lm.seq from public.messages lm
                         where lm.id = cm.last_read_message_id),
      'last_message_at', coalesce(
        (select max(m.created_at) from public.messages m
          where m.chat_id = c.id and m.deleted_at is null
            and (m.scheduled_at is null or m.scheduled_at <= now())),
        c.last_message_at,
        c.created_at)
    ) as d
    from public.chat_members cm
    join public.chats c on c.id = cm.chat_id
    where cm.user_id = auth.uid()
      and (c.type <> 'direct'
           or cm.is_pinned
           or cm.is_archived
           or cm.is_unread_marked
           or coalesce(cm.draft_text, '') <> ''
           or exists (select 1 from public.messages m
                       where m.chat_id = c.id and m.deleted_at is null
                         and (m.scheduled_at is null
                              or m.scheduled_at <= now())))
  ) s
$fn$;
revoke all on function public.get_dialogs_full() from public, anon;
grant execute on function public.get_dialogs_full() to authenticated;
