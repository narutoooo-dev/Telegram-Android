-- v45: Topics end-to-end (forum message threading, per-topic unread /
-- mentions / reactions / poll votes / notify / drafts, root service
-- messages, closed-topic enforcement, per-user forum view).
-- Telegram Supabase project iupoiaczrjmuuiqawziy ONLY. Additive; the only
-- rows removed are by flash_topic_delete_history at an admin's request.
-- Apply BEFORE the matching client build.
--
-- Root causes this fixes (audit 2026-12-21):
--  * A topic's TL id was a hash of forum_topics.id, which is not a
--    message. Sending in a non-General topic put that uuid in
--    messages.reply_to_id / thread_root_id, both FKs to messages(id),
--    so every send in a topic failed. Original Telegram: topic id IS
--    the topic-create service message id; messages in the topic carry
--    reply_to{forum_topic, reply_to_msg_id=topic id} (plain) or
--    {forum_topic, reply_to_top_id=topic id} (reply inside).
--  * toMessage never set forum_topic/reply_to_top_id, so even stored
--    topic messages rendered in General / view-as-messages only.
--  * getReplies ignored add_offset paging and General (id 1) resolved
--    to no uuid, so General topic history was empty from the server.
--  * forumTopic() always returned unread/mentions/reactions = 0,
--    top_message = topic id, empty notify_settings: badges, previews
--    and per-topic mute never worked. Topic notify fell through to the
--    global "all" key on the client.
--  * Creating a forum directly (create_chat_with_members) never made
--    the General topic; only toggling forum on an existing group did.
--  * view_forum_as_messages / forum_tabs / forum_sidebar were stored
--    on chats: one member toggling changed every member's view.
--  * Closed topics accepted sends from anyone; deleteTopicHistory
--    deleted by a thread_root_id that could never match.

-- ---------- schema ----------
alter table public.forum_topics
  add column if not exists root_message_id uuid
    references public.messages(id) on delete set null,
  add column if not exists root_seq bigint;
create unique index if not exists forum_topics_root_message_uidx
  on public.forum_topics(root_message_id) where root_message_id is not null;
create unique index if not exists forum_topics_general_uidx
  on public.forum_topics(chat_id) where is_general;
create index if not exists forum_topics_root_seq_idx
  on public.forum_topics(chat_id, root_seq);

alter table public.messages
  add column if not exists topic_id uuid
    references public.forum_topics(id) on delete set null,
  add column if not exists topic_seq bigint;
create index if not exists messages_topic_idx
  on public.messages(chat_id, topic_id, seq desc)
  where topic_id is not null;
create index if not exists messages_thread_root_seq_idx
  on public.messages(thread_root_id, seq)
  where thread_root_id is not null;

-- Per-user per-topic state: read marker, mentions/reactions/votes
-- markers, notify settings, draft. One row per (topic, user).
create table if not exists public.forum_topic_members (
  chat_id uuid not null references public.chats(id) on delete cascade,
  topic_id uuid not null references public.forum_topics(id) on delete cascade,
  user_id uuid not null,
  last_read_seq bigint not null default 0,
  mentions_read_seq bigint not null default 0,
  reactions_read_id bigint not null default 0,
  votes_read_id bigint not null default 0,
  notify_settings jsonb not null default '{}'::jsonb,
  draft_text text not null default '',
  draft_reply_to_seq bigint,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  primary key (topic_id, user_id)
);
create index if not exists forum_topic_members_chat_user_idx
  on public.forum_topic_members(chat_id, user_id);
alter table public.forum_topic_members enable row level security;
drop policy if exists forum_topic_members_read on public.forum_topic_members;
create policy forum_topic_members_read on public.forum_topic_members
  for select using (user_id = auth.uid() or public.is_owner_or_admin());
revoke insert, update, delete on public.forum_topic_members
  from anon, authenticated;
do $$
begin
  if not exists (select 1 from pg_publication_tables
                 where pubname = 'supabase_realtime'
                   and schemaname = 'public'
                   and tablename = 'forum_topic_members') then
    alter publication supabase_realtime add table public.forum_topic_members;
  end if;
end $$;

alter table public.message_reactions
  add column if not exists id bigint generated always as identity;
alter table public.poll_votes
  add column if not exists id bigint generated always as identity;

-- Per-user forum view (original channels.toggleViewForumAsMessages and
-- the tabs/sidebar choice are per account, not per chat).
alter table public.chat_members
  add column if not exists view_forum_as_messages boolean not null default false,
  add column if not exists forum_tabs boolean not null default false,
  add column if not exists forum_sidebar boolean not null default false,
  -- Message seq at join time: pre-join history is not unread. A
  -- timestamp comparison breaks when join and first messages share a
  -- transaction timestamp (now() is transaction start).
  add column if not exists joined_seq bigint not null default 0;

create or replace function public.flash_member_joined_seq()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if coalesce(new.joined_seq, 0) = 0 then
    select coalesce(max(seq), 0) into new.joined_seq
      from public.messages where chat_id = new.chat_id;
  end if;
  return new;
end $$;
drop trigger if exists chat_members_joined_seq on public.chat_members;
create trigger chat_members_joined_seq
  before insert on public.chat_members
  for each row execute function public.flash_member_joined_seq();

-- ---------- helpers ----------
-- Does this user hold manage_topics in this chat? (flash_admin_right is
-- caller-based; the send guard needs the sender, who may be a bot row.)
create or replace function public.flash_user_manage_topics(
    p_chat uuid, p_user uuid)
returns boolean language sql stable security definer
set search_path = public as $$
  select p_user is not null and (
    exists (select 1 from public.chats c
             where c.id = p_chat and c.owner_id = p_user)
    or exists (select 1 from public.chat_members m
                where m.chat_id = p_chat and m.user_id = p_user
                  and m.role = 'admin'
                  and (coalesce(m.admin_rights, '{}'::jsonb) = '{}'::jsonb
                       or coalesce((m.admin_rights ->> 'manage_topics')::boolean,
                                   false))))
$$;
revoke all on function public.flash_user_manage_topics(uuid, uuid)
  from public, anon;
grant execute on function public.flash_user_manage_topics(uuid, uuid)
  to authenticated;

-- Guarantee General exists for a forum chat and adopt pre-forum /
-- unassigned messages into it. Returns the General topic id.
create or replace function public.flash_ensure_general(p_chat uuid)
returns uuid language plpgsql security definer set search_path = public as $$
declare v_general uuid; v_owner uuid; v_type text;
begin
  select type, owner_id into v_type, v_owner
    from public.chats where id = p_chat;
  if v_type is distinct from 'forum' then return null; end if;
  select id into v_general from public.forum_topics
   where chat_id = p_chat and is_general;
  if v_general is null then
    insert into public.forum_topics(chat_id, title, is_general, created_by)
    values (p_chat, 'General', true, coalesce(auth.uid(), v_owner))
    on conflict do nothing
    returning id into v_general;
    if v_general is null then
      select id into v_general from public.forum_topics
       where chat_id = p_chat and is_general;
    end if;
  end if;
  -- Messages with no topic in a forum chat are General messages
  -- (original: everything before topics were enabled lives in General).
  -- Discussion-thread roots keep thread_root_id; only topic fields set.
  update public.messages
     set topic_id = v_general, topic_seq = 1
   where chat_id = p_chat and topic_id is null
     and coalesce(media ->> 'type', '') <> 'forum_topic_create';
  return v_general;
end $$;
revoke all on function public.flash_ensure_general(uuid) from public, anon;
grant execute on function public.flash_ensure_general(uuid) to authenticated;

-- Forum switched on (create or toggle): General + adoption, whoever
-- flipped it and through whichever RPC wrote chats.type.
create or replace function public.flash_forum_on()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if new.type = 'forum' then
    perform public.flash_ensure_general(new.id);
  end if;
  return new;
end $$;
drop trigger if exists chats_forum_general on public.chats;
create trigger chats_forum_general
  after insert or update of type on public.chats
  for each row when (new.type = 'forum')
  execute function public.flash_forum_on();

-- Backfill roots for topics created before v45 and adopt their chats.
do $$
declare t record; v_msg public.messages;
begin
  for t in select * from public.forum_topics
            where not is_general and root_message_id is null loop
    insert into public.messages(chat_id, sender_id, text, kind, media,
                                topic_id, created_at)
    values (t.chat_id, t.created_by, '', 'service',
            jsonb_build_object('type', 'forum_topic_create',
                               'title', t.title,
                               'icon_color', t.icon_color,
                               'icon_emoji_id', t.icon_emoji_id,
                               'topic_id', t.id),
            t.id, t.created_at)
    returning * into v_msg;
    update public.forum_topics
       set root_message_id = v_msg.id, root_seq = v_msg.seq
     where id = t.id;
    update public.messages set topic_seq = v_msg.seq where id = v_msg.id;
  end loop;
end $$;
select public.flash_ensure_general(id) from public.chats where type = 'forum';

-- Seed per-topic markers from the legacy global marker so existing
-- unread state does not resurrect on upgrade.
insert into public.forum_topic_members(chat_id, topic_id, user_id,
                                       last_read_seq, reactions_read_id,
                                       votes_read_id)
select ft.chat_id, ft.id, cm.user_id,
       coalesce((select lm.seq from public.messages lm
                  where lm.id = cm.last_read_message_id), 0),
       coalesce((select max(mr.id) from public.message_reactions mr
                  join public.messages m on m.id = mr.message_id
                  where m.topic_id = ft.id and mr.user_id <> cm.user_id), 0),
       coalesce((select max(pv.id) from public.poll_votes pv
                  join public.polls p on p.id = pv.poll_id
                  join public.messages m on m.id = p.message_id
                  where m.topic_id = ft.id and pv.user_id <> cm.user_id), 0)
  from public.forum_topics ft
  join public.chat_members cm on cm.chat_id = ft.chat_id
on conflict (topic_id, user_id) do nothing;

-- ---------- send guard: resolve topic, enforce closed ----------
create or replace function public.flash_resolve_topic()
returns trigger language plpgsql security definer set search_path = public as $$
declare
  v_type text; v_topic public.forum_topics; v_reply public.messages;
begin
  select type into v_type from public.chats where id = new.chat_id;
  if v_type is distinct from 'forum' then
    -- Replying to a message that lives in a topic of THIS chat keeps
    -- the thread even if the chat was toggled back to megagroup.
    if new.topic_id is null and new.reply_to_id is not null then
      select * into v_reply from public.messages
       where id = new.reply_to_id and chat_id = new.chat_id;
      if found and v_reply.topic_id is not null then
        new.topic_id := v_reply.topic_id;
        new.topic_seq := v_reply.topic_seq;
        if new.thread_root_id is null and v_reply.thread_root_id is not null then
          new.thread_root_id := v_reply.thread_root_id;
        end if;
      end if;
    end if;
    return new;
  end if;

  if new.topic_id is null then
    -- Plain topic send: reply_to is the topic root service message.
    -- Reply inside a topic: thread_root is the root.
    select * into v_topic from public.forum_topics
     where chat_id = new.chat_id
       and (root_message_id = new.thread_root_id
            or root_message_id = new.reply_to_id)
     limit 1;
    if found then
      new.topic_id := v_topic.id;
      new.topic_seq := v_topic.root_seq;
      new.thread_root_id := v_topic.root_message_id;
      if new.reply_to_id = v_topic.root_message_id then
        new.reply_to_id := null;
      end if;
    elsif new.reply_to_id is not null then
      select * into v_reply from public.messages
       where id = new.reply_to_id and chat_id = new.chat_id;
      if found and v_reply.topic_id is not null then
        new.topic_id := v_reply.topic_id;
        new.topic_seq := v_reply.topic_seq;
        if new.thread_root_id is null then
          new.thread_root_id := v_reply.thread_root_id;
        end if;
      end if;
    end if;
  end if;

  if new.topic_id is null then
    -- No topic named: General (also plain sends in view-as-messages
    -- that are not replies into a topic, matching the original).
    new.topic_id := public.flash_ensure_general(new.chat_id);
    new.topic_seq := 1;
  else
    select * into v_topic from public.forum_topics where id = new.topic_id;
    if found and new.topic_seq is null then
      new.topic_seq := case when v_topic.is_general then 1
                            else v_topic.root_seq end;
    end if;
  end if;

  -- Closed topic: only manage_topics admins (and the platform owner
  -- path via sender role) may post; service rows always land.
  if new.kind <> 'service' and new.sender_id is not null then
    select * into v_topic from public.forum_topics where id = new.topic_id;
    if found and v_topic.closed
       and not public.flash_user_manage_topics(new.chat_id, new.sender_id)
       and not public.is_owner_or_admin() then
      raise exception 'TOPIC_CLOSED';
    end if;
  end if;
  return new;
end $$;
drop trigger if exists messages_resolve_topic on public.messages;
create trigger messages_resolve_topic
  before insert on public.messages
  for each row execute function public.flash_resolve_topic();

-- ---------- topic create / edit / close / hide / pin ----------
create or replace function public.flash_topic_upsert(
    p_chat uuid, p_topic uuid default null, p_title text default null,
    p_icon_color int default null, p_icon_emoji_id text default null,
    p_closed boolean default null, p_hidden boolean default null,
    p_pinned boolean default null)
returns public.forum_topics language plpgsql security definer
set search_path = public as $$
declare
  v_row public.forum_topics; v_manage boolean; v_msg public.messages;
  v_edit jsonb;
begin
  if not public.is_chat_member(p_chat) and not public.is_owner_or_admin() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if not exists (select 1 from public.chats
                 where id = p_chat and type = 'forum') then
    raise exception 'CHANNEL_INVALID';
  end if;
  perform public.flash_ensure_general(p_chat);
  -- Creating a topic follows the group's manage_topics permission
  -- (chats.permissions is the default banned-rights jsonb: true means
  -- restricted); editing needs the admin right or topic ownership.
  v_manage := public.flash_admin_right(p_chat, 'manage_topics')
    or not coalesce((select (permissions ->> 'manage_topics')::boolean
                     from public.chats where id = p_chat), false);
  if p_topic is null then
    if not v_manage then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
    insert into public.forum_topics(chat_id, title, icon_color,
        icon_emoji_id, created_by)
    values (p_chat, coalesce(nullif(p_title, ''), 'Topic'),
            coalesce(p_icon_color, 0), nullif(p_icon_emoji_id, ''), auth.uid())
    returning * into v_row;
    -- Root service message: its seq is the topic's TL id everywhere
    -- (history thread, deep link, search top_msg_id, notify peer).
    insert into public.messages(chat_id, sender_id, text, kind, media, topic_id)
    values (p_chat, auth.uid(), '', 'service',
            jsonb_build_object('type', 'forum_topic_create',
                               'title', v_row.title,
                               'icon_color', v_row.icon_color,
                               'icon_emoji_id', v_row.icon_emoji_id,
                               'topic_id', v_row.id),
            v_row.id)
    returning * into v_msg;
    update public.forum_topics
       set root_message_id = v_msg.id, root_seq = v_msg.seq
     where id = v_row.id
    returning * into v_row;
    update public.messages set topic_seq = v_msg.seq where id = v_msg.id;
    return v_row;
  end if;
  select * into v_row from public.forum_topics
   where id = p_topic and chat_id = p_chat for update;
  if not found then raise exception 'TOPIC_DELETED'; end if;
  if not public.flash_admin_right(p_chat, 'manage_topics')
     and v_row.created_by <> auth.uid() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if (p_pinned is not null or p_hidden is not null)
     and not public.flash_admin_right(p_chat, 'manage_topics') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  v_edit := '{}'::jsonb;
  if not v_row.is_general and nullif(p_title, '') is not null
     and p_title <> v_row.title then
    v_edit := v_edit || jsonb_build_object('title', p_title);
  end if;
  if not v_row.is_general and p_icon_emoji_id is not null
     and nullif(p_icon_emoji_id, '') is distinct from v_row.icon_emoji_id then
    v_edit := v_edit || jsonb_build_object(
      'icon_emoji_id', nullif(p_icon_emoji_id, ''));
  end if;
  if p_closed is not null and p_closed <> v_row.closed then
    v_edit := v_edit || jsonb_build_object('closed', p_closed);
  end if;
  if p_hidden is not null and p_hidden <> v_row.hidden then
    v_edit := v_edit || jsonb_build_object('hidden', p_hidden);
  end if;
  update public.forum_topics set
    title = case when is_general then title
                 else coalesce(nullif(p_title, ''), title) end,
    icon_color = case when is_general then icon_color
                      else coalesce(p_icon_color, icon_color) end,
    icon_emoji_id = case when is_general then icon_emoji_id
                         when p_icon_emoji_id is null then icon_emoji_id
                         else nullif(p_icon_emoji_id, '') end,
    closed = coalesce(p_closed, closed),
    hidden = coalesce(p_hidden, hidden),
    pinned = coalesce(p_pinned, pinned),
    updated_at = now()
  where id = p_topic
  returning * into v_row;
  -- Original service line in the topic for title/icon/close/hide edits
  -- (pin/reorder have none). General edits land in General.
  if v_edit <> '{}'::jsonb then
    insert into public.messages(chat_id, sender_id, text, kind, media,
                                topic_id, topic_seq, thread_root_id)
    values (p_chat, auth.uid(), '', 'service',
            jsonb_build_object('type', 'forum_topic_edit',
                               'topic_id', v_row.id) || v_edit,
            v_row.id,
            case when v_row.is_general then 1 else v_row.root_seq end,
            v_row.root_message_id);
  end if;
  return v_row;
end $$;
revoke all on function public.flash_topic_upsert(uuid, uuid, text, int, text, boolean, boolean, boolean) from public, anon;
grant execute on function public.flash_topic_upsert(uuid, uuid, text, int, text, boolean, boolean, boolean) to authenticated;

-- Resolve a TL topic id (1 = General, else root seq) to the topic row.
create or replace function public.flash_topic_by_seq(
    p_chat uuid, p_topic_seq bigint)
returns public.forum_topics language sql stable security definer
set search_path = public as $$
  select * from public.forum_topics
   where chat_id = p_chat
     and ((p_topic_seq = 1 and is_general) or root_seq = p_topic_seq)
   limit 1
$$;
revoke all on function public.flash_topic_by_seq(uuid, bigint) from public, anon;
grant execute on function public.flash_topic_by_seq(uuid, bigint) to authenticated;

-- ---------- topic list with real counters ----------
create or replace function public.flash_forum_topics(p_chat uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_me uuid := auth.uid(); v_member boolean; v_public boolean;
  v_username text; v_result jsonb;
begin
  if v_me is null then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select is_public into v_public from public.chats where id = p_chat;
  v_member := public.is_chat_member(p_chat) or public.is_owner_or_admin();
  if not v_member and not coalesce(v_public, false) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  perform public.flash_ensure_general(p_chat);
  select username into v_username from public.profiles where id = v_me;
  if v_member then
    -- Seed my state rows: history from before I joined is read.
    insert into public.forum_topic_members(
        chat_id, topic_id, user_id, last_read_seq)
    select ft.chat_id, ft.id, v_me,
           coalesce((select max(m.seq) from public.messages m
                      where m.topic_id = ft.id
                        and m.seq <= cm.joined_seq), 0)
      from public.forum_topics ft
      join public.chat_members cm
        on cm.chat_id = ft.chat_id and cm.user_id = v_me
     where ft.chat_id = p_chat
    on conflict (topic_id, user_id) do nothing;
  end if;
  select coalesce(jsonb_agg(t order by t_pinned desc, t_pinned_order asc,
                            t_top_seq desc), '[]'::jsonb)
    into v_result
  from (
    select jsonb_build_object(
      'id', ft.id, 'chat_id', ft.chat_id, 'title', ft.title,
      'icon_color', ft.icon_color, 'icon_emoji_id', ft.icon_emoji_id,
      'closed', ft.closed, 'hidden', ft.hidden, 'pinned', ft.pinned,
      'pinned_order', ft.pinned_order, 'is_general', ft.is_general,
      'created_by', ft.created_by, 'created_at', ft.created_at,
      'root_message_id', ft.root_message_id, 'root_seq', ft.root_seq,
      'top_message', (select to_jsonb(m) from public.messages m
                       where m.topic_id = ft.id and m.deleted_at is null
                         and (m.scheduled_at is null
                              or m.scheduled_at <= now())
                       order by m.seq desc limit 1),
      'top_seq', coalesce((select max(m.seq) from public.messages m
                            where m.topic_id = ft.id
                              and m.deleted_at is null
                              and (m.scheduled_at is null
                                   or m.scheduled_at <= now())), 0),
      'total_count', (select count(*) from public.messages m
                       where m.topic_id = ft.id and m.deleted_at is null
                         and (m.scheduled_at is null
                              or m.scheduled_at <= now()
                              or m.sender_id = v_me)),
      'unread_count', case when not v_member then 0 else
        (select count(*) from public.messages m
          where m.topic_id = ft.id and m.deleted_at is null
            and m.kind <> 'service'
            and (m.sender_id is null or m.sender_id <> v_me)
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and m.seq > coalesce(tm.last_read_seq, 0)) end,
      'unread_mentions_count', case when not v_member then 0 else
        (select count(*) from public.messages m
          where m.topic_id = ft.id and m.deleted_at is null
            and m.kind <> 'service'
            and (m.sender_id is null or m.sender_id <> v_me)
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and m.seq > greatest(coalesce(tm.last_read_seq, 0),
                                 coalesce(tm.mentions_read_seq, 0))
            and (exists (select 1 from jsonb_array_elements(
                           coalesce(m.entities, '[]'::jsonb)) e
                          where (e ->> 'type' = 'mention_name'
                                 and e ->> 'user_id' = v_me::text)
                             or (e ->> 'type' = 'mention'
                                 and v_username is not null
                                 and lower(substring(m.text
                                       from (e ->> 'offset')::int + 2
                                       for (e ->> 'length')::int - 1))
                                     = lower(v_username)))
                 or exists (select 1 from public.messages r
                             where r.id = m.reply_to_id
                               and r.sender_id = v_me))) end,
      'unread_reactions_count', case when not v_member then 0 else
        (select count(*) from public.message_reactions mr
          join public.messages m on m.id = mr.message_id
          where m.topic_id = ft.id and m.sender_id = v_me
            and mr.user_id <> v_me
            and mr.id > coalesce(tm.reactions_read_id, 0)) end,
      'unread_poll_votes_count', case when not v_member then 0 else
        (select count(*) from public.poll_votes pv
          join public.polls p on p.id = pv.poll_id
          join public.messages m on m.id = p.message_id
          where m.topic_id = ft.id and m.sender_id = v_me
            and pv.user_id <> v_me
            and pv.id > coalesce(tm.votes_read_id, 0)) end,
      'read_inbox_max_id', coalesce(tm.last_read_seq, 0),
      'read_outbox_max_id', coalesce(
        (select max(om.last_read_seq) from public.forum_topic_members om
          where om.topic_id = ft.id and om.user_id <> v_me), 0),
      'notify_settings', coalesce(tm.notify_settings, '{}'::jsonb),
      'draft_text', coalesce(tm.draft_text, ''),
      'draft_reply_to_seq', tm.draft_reply_to_seq
    ) as t,
    ft.pinned as t_pinned, ft.pinned_order as t_pinned_order,
    coalesce((select max(m.seq) from public.messages m
               where m.topic_id = ft.id and m.deleted_at is null), 0)
      as t_top_seq
    from public.forum_topics ft
    left join public.forum_topic_members tm
      on tm.topic_id = ft.id and tm.user_id = v_me
    where ft.chat_id = p_chat
  ) s;
  return v_result;
end $$;
revoke all on function public.flash_forum_topics(uuid) from public, anon;
grant execute on function public.flash_forum_topics(uuid) to authenticated;

-- ---------- per-topic read / mentions / reactions / votes ----------
create or replace function public.flash_topic_read(
    p_chat uuid, p_topic_seq bigint, p_max_seq bigint)
returns boolean language plpgsql security definer set search_path = public as $$
declare v_topic public.forum_topics; v_msg public.messages;
begin
  if not public.is_chat_member(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  v_topic := public.flash_topic_by_seq(p_chat, p_topic_seq);
  if v_topic.id is null then raise exception 'TOPIC_DELETED'; end if;
  select * into v_msg from public.messages
   where chat_id = p_chat and topic_id = v_topic.id
     and seq <= p_max_seq and deleted_at is null
   order by seq desc limit 1;
  insert into public.forum_topic_members(chat_id, topic_id, user_id,
                                         last_read_seq)
  values (p_chat, v_topic.id, auth.uid(),
          coalesce(v_msg.seq, 0))
  on conflict (topic_id, user_id) do update
    set last_read_seq = greatest(
          public.forum_topic_members.last_read_seq, excluded.last_read_seq),
        updated_at = now();
  -- Receipts for this topic only: reading topic A must not mark
  -- topic B read for the sender's ticks / read-by list.
  if v_msg.id is not null then
    insert into public.message_receipts(
        message_id, chat_id, user_id, delivered_at, read_at)
    select m.id, p_chat, auth.uid(), now(), now()
      from public.messages m
     where m.chat_id = p_chat and m.topic_id = v_topic.id
       and m.seq <= v_msg.seq and m.deleted_at is null
       and (m.sender_id is null or m.sender_id <> auth.uid())
       and (m.created_at > now() - interval '8 days' or m.id = v_msg.id)
    on conflict (message_id, user_id) do update
       set delivered_at = coalesce(public.message_receipts.delivered_at, now()),
           read_at = coalesce(public.message_receipts.read_at, now());
  end if;
  return true;
end $$;
revoke all on function public.flash_topic_read(uuid, bigint, bigint) from public, anon;
grant execute on function public.flash_topic_read(uuid, bigint, bigint) to authenticated;

-- kind: mentions | reactions | poll_votes. Clears that badge in one
-- topic (p_topic_seq given) or the whole chat (null).
create or replace function public.flash_topic_clear(
    p_chat uuid, p_topic_seq bigint, p_kind text)
returns boolean language plpgsql security definer set search_path = public as $$
declare v_topic public.forum_topics;
begin
  if not public.is_chat_member(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if p_topic_seq is not null then
    v_topic := public.flash_topic_by_seq(p_chat, p_topic_seq);
    if v_topic.id is null then raise exception 'TOPIC_DELETED'; end if;
  end if;
  insert into public.forum_topic_members(chat_id, topic_id, user_id)
  select p_chat, ft.id, auth.uid() from public.forum_topics ft
   where ft.chat_id = p_chat
     and (v_topic.id is null or ft.id = v_topic.id)
  on conflict (topic_id, user_id) do nothing;
  update public.forum_topic_members tm set
    mentions_read_seq = case when p_kind = 'mentions' then greatest(
        tm.mentions_read_seq,
        coalesce((select max(m.seq) from public.messages m
                   where m.topic_id = tm.topic_id), 0))
      else tm.mentions_read_seq end,
    reactions_read_id = case when p_kind = 'reactions' then greatest(
        tm.reactions_read_id,
        coalesce((select max(mr.id) from public.message_reactions mr
                   join public.messages m on m.id = mr.message_id
                   where m.topic_id = tm.topic_id), 0))
      else tm.reactions_read_id end,
    votes_read_id = case when p_kind = 'poll_votes' then greatest(
        tm.votes_read_id,
        coalesce((select max(pv.id) from public.poll_votes pv
                   join public.polls p on p.id = pv.poll_id
                   join public.messages m on m.id = p.message_id
                   where m.topic_id = tm.topic_id), 0))
      else tm.votes_read_id end,
    updated_at = now()
   where tm.chat_id = p_chat and tm.user_id = auth.uid()
     and (v_topic.id is null or tm.topic_id = v_topic.id);
  return true;
end $$;
revoke all on function public.flash_topic_clear(uuid, bigint, text) from public, anon;
grant execute on function public.flash_topic_clear(uuid, bigint, text) to authenticated;

-- Unread mention/reaction/vote message rows for the original jump
-- lists (getUnreadMentions / getUnreadReactions / getUnreadPollVotes).
create or replace function public.flash_topic_unread(
    p_chat uuid, p_topic_seq bigint, p_kind text, p_limit int)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid := auth.uid(); v_username text; v_result jsonb;
begin
  if not public.is_chat_member(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  select username into v_username from public.profiles where id = v_me;
  select coalesce(jsonb_agg(to_jsonb(m) order by m.seq desc), '[]'::jsonb)
    into v_result
  from (
    select distinct msg.* from public.messages msg
    left join public.forum_topic_members tm
      on tm.topic_id = msg.topic_id and tm.user_id = v_me
    where msg.chat_id = p_chat and msg.deleted_at is null
      and (p_topic_seq is null or msg.topic_seq = p_topic_seq)
      and case p_kind
        when 'mentions' then
          msg.kind <> 'service'
          and (msg.sender_id is null or msg.sender_id <> v_me)
          and msg.seq > greatest(coalesce(tm.last_read_seq, 0),
                                 coalesce(tm.mentions_read_seq, 0))
          and (exists (select 1 from jsonb_array_elements(
                         coalesce(msg.entities, '[]'::jsonb)) e
                        where (e ->> 'type' = 'mention_name'
                               and e ->> 'user_id' = v_me::text)
                           or (e ->> 'type' = 'mention'
                               and v_username is not null
                               and lower(substring(msg.text
                                     from (e ->> 'offset')::int + 2
                                     for (e ->> 'length')::int - 1))
                                   = lower(v_username)))
               or exists (select 1 from public.messages r
                           where r.id = msg.reply_to_id
                             and r.sender_id = v_me))
        when 'reactions' then
          msg.sender_id = v_me and exists (
            select 1 from public.message_reactions mr
             where mr.message_id = msg.id and mr.user_id <> v_me
               and mr.id > coalesce(tm.reactions_read_id, 0))
        when 'poll_votes' then
          msg.sender_id = v_me and exists (
            select 1 from public.poll_votes pv
            join public.polls p on p.id = pv.poll_id
             where p.message_id = msg.id and pv.user_id <> v_me
               and pv.id > coalesce(tm.votes_read_id, 0))
        else false end
    order by msg.seq desc
    limit greatest(1, least(coalesce(p_limit, 50), 100))
  ) m;
  return v_result;
end $$;
revoke all on function public.flash_topic_unread(uuid, bigint, text, int) from public, anon;
grant execute on function public.flash_topic_unread(uuid, bigint, text, int) to authenticated;

-- ---------- topic notify / draft / delete history ----------
create or replace function public.flash_topic_notify(
    p_chat uuid, p_topic_seq bigint, p_settings jsonb)
returns boolean language plpgsql security definer set search_path = public as $$
declare v_topic public.forum_topics;
begin
  if not public.is_chat_member(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  v_topic := public.flash_topic_by_seq(p_chat, p_topic_seq);
  if v_topic.id is null then raise exception 'TOPIC_DELETED'; end if;
  insert into public.forum_topic_members(chat_id, topic_id, user_id,
                                         notify_settings)
  values (p_chat, v_topic.id, auth.uid(), coalesce(p_settings, '{}'::jsonb))
  on conflict (topic_id, user_id) do update
    set notify_settings = excluded.notify_settings, updated_at = now();
  return true;
end $$;
revoke all on function public.flash_topic_notify(uuid, bigint, jsonb) from public, anon;
grant execute on function public.flash_topic_notify(uuid, bigint, jsonb) to authenticated;

create or replace function public.flash_topic_draft(
    p_chat uuid, p_topic_seq bigint, p_text text, p_reply_to_seq bigint)
returns boolean language plpgsql security definer set search_path = public as $$
declare v_topic public.forum_topics; v_reply bigint := p_reply_to_seq;
begin
  if not public.is_chat_member(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  -- p_topic_seq is the draft reply hint: topic root seq for a plain
  -- topic draft, a message seq for a reply draft, 1/null for General.
  v_topic := public.flash_topic_by_seq(p_chat, p_topic_seq);
  if v_topic.id is null and p_topic_seq is not null then
    select ft.* into v_topic from public.messages m
    join public.forum_topics ft on ft.id = m.topic_id
     where m.chat_id = p_chat and m.seq = p_topic_seq;
    if v_topic.id is not null then v_reply := p_topic_seq; end if;
  end if;
  if v_topic.id is null then
    v_topic := public.flash_topic_by_seq(p_chat, 1);
  end if;
  if v_topic.id is null then return false; end if;
  insert into public.forum_topic_members(chat_id, topic_id, user_id,
                                         draft_text, draft_reply_to_seq)
  values (p_chat, v_topic.id, auth.uid(), coalesce(p_text, ''),
          v_reply)
  on conflict (topic_id, user_id) do update
    set draft_text = excluded.draft_text,
        draft_reply_to_seq = excluded.draft_reply_to_seq,
        updated_at = now();
  return true;
end $$;
revoke all on function public.flash_topic_draft(uuid, bigint, text, bigint) from public, anon;
grant execute on function public.flash_topic_draft(uuid, bigint, text, bigint) to authenticated;

-- Delete a topic and its history (General: history only, topic stays).
-- manage_topics admin only, as in the original.
create or replace function public.flash_topic_delete_history(
    p_chat uuid, p_topic_seq bigint)
returns int language plpgsql security definer set search_path = public as $$
declare v_topic public.forum_topics; v_count int;
begin
  if not public.flash_admin_right(p_chat, 'manage_topics') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  v_topic := public.flash_topic_by_seq(p_chat, p_topic_seq);
  if v_topic.id is null then raise exception 'TOPIC_DELETED'; end if;
  delete from public.messages
   where chat_id = p_chat and topic_id = v_topic.id
     and (not v_topic.is_general or kind <> 'service'
          or coalesce(media ->> 'type', '') = 'forum_topic_edit');
  get diagnostics v_count = row_count;
  if not v_topic.is_general then
    delete from public.forum_topics where id = v_topic.id;
  end if;
  return v_count;
end $$;
revoke all on function public.flash_topic_delete_history(uuid, bigint) from public, anon;
grant execute on function public.flash_topic_delete_history(uuid, bigint) to authenticated;

-- ---------- topic history / thread replies with original paging ----------
-- getReplies semantics: window of p_limit around p_offset_id shifted by
-- p_add_offset (negative = older), newest first, plus total count.
-- Root is a topic (seq 1 = General) or a discussion post.
create or replace function public.flash_replies(
    p_chat uuid, p_root_seq bigint, p_offset_id bigint,
    p_add_offset int, p_limit int)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_topic public.forum_topics; v_root uuid; v_result jsonb;
begin
  if not public.is_chat_member(p_chat)
     and not exists (select 1 from public.chats
                      where id = p_chat and is_public) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  v_topic := public.flash_topic_by_seq(p_chat, p_root_seq);
  if v_topic.id is null then
    select id into v_root from public.messages
     where chat_id = p_chat and seq = p_root_seq;
  end if;
  with scoped as (
    select m.*, row_number() over (order by m.seq desc) as rn,
           count(*) over () as total
      from public.messages m
     where m.chat_id = p_chat and m.deleted_at is null
       and (m.scheduled_at is null or m.scheduled_at <= now()
            or m.sender_id = auth.uid())
       and case when v_topic.id is not null
                then m.topic_id = v_topic.id
                else m.thread_root_id = v_root end
  ), anchor as (
    select coalesce(
      (select rn from scoped where seq = p_offset_id),
      (select count(*) + 1 from scoped where seq > p_offset_id),
      1) as rn
  )
  select jsonb_build_object(
    'count', coalesce((select max(total) from scoped), 0),
    'messages', coalesce((
      select jsonb_agg(to_jsonb(s) - 'rn' - 'total' order by s.seq desc)
        from scoped s, anchor a
       where s.rn >= greatest(1, a.rn + coalesce(p_add_offset, 0))
         and s.rn < greatest(1, a.rn + coalesce(p_add_offset, 0))
                    + greatest(1, least(coalesce(p_limit, 50), 100))), '[]'::jsonb))
    into v_result;
  return v_result;
end $$;
revoke all on function public.flash_replies(uuid, bigint, bigint, int, int) from public, anon;
grant execute on function public.flash_replies(uuid, bigint, bigint, int, int) to authenticated;

-- ---------- per-user forum view ----------
create or replace function public.flash_forum_view(
    p_chat uuid, p_view_as_messages boolean,
    p_tabs boolean, p_sidebar boolean)
returns boolean language plpgsql security definer set search_path = public as $$
begin
  if not public.is_chat_member(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.chat_members set
    view_forum_as_messages = coalesce(p_view_as_messages,
                                      view_forum_as_messages),
    forum_tabs = coalesce(p_tabs, forum_tabs),
    forum_sidebar = coalesce(p_sidebar, forum_sidebar)
   where chat_id = p_chat and user_id = auth.uid();
  return true;
end $$;
revoke all on function public.flash_forum_view(uuid, boolean, boolean, boolean) from public, anon;
grant execute on function public.flash_forum_view(uuid, boolean, boolean, boolean) to authenticated;

-- ---------- mark_read: topic marker + topic-scoped receipts ----------
create or replace function public.mark_read(p_chat uuid, p_message uuid)
returns void language plpgsql security definer set search_path = public as $$
declare
  v_msg public.messages; v_current_seq bigint;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not a member';
  end if;
  select * into v_msg from public.messages
   where id = p_message and chat_id = p_chat and deleted_at is null;
  if not found then raise exception 'MSG_ID_INVALID'; end if;
  -- Per-topic marker first (monotonic), even when the global marker is
  -- already past this message from another topic.
  if v_msg.topic_id is not null then
    insert into public.forum_topic_members(chat_id, topic_id, user_id,
                                           last_read_seq)
    values (p_chat, v_msg.topic_id, auth.uid(), v_msg.seq)
    on conflict (topic_id, user_id) do update
      set last_read_seq = greatest(
            public.forum_topic_members.last_read_seq, excluded.last_read_seq),
          updated_at = now();
  end if;
  select lm.seq into v_current_seq
    from public.chat_members cm
    left join public.messages lm on lm.id = cm.last_read_message_id
   where cm.chat_id = p_chat and cm.user_id = auth.uid();
  if v_current_seq is not null and v_current_seq >= v_msg.seq then
    return;
  end if;
  update public.chat_members
     set last_read_message_id = p_message, last_read_at = now(),
         last_delivered_message_id = p_message, last_delivered_at = now()
   where chat_id = p_chat and user_id = auth.uid();
  insert into public.message_receipts(
      message_id, chat_id, user_id, delivered_at, read_at)
  select m.id, p_chat, auth.uid(), now(), now()
    from public.messages m
   where m.chat_id = p_chat
     and m.seq <= v_msg.seq
     and m.deleted_at is null
     and (m.sender_id is null or m.sender_id <> auth.uid())
     and (v_msg.topic_id is null or m.topic_id = v_msg.topic_id)
     and (m.created_at > now() - interval '8 days' or m.id = p_message)
  on conflict (message_id, user_id) do update
     set delivered_at = coalesce(public.message_receipts.delivered_at, now()),
         read_at = coalesce(public.message_receipts.read_at, now());
end $$;

-- ---------- dialogs: forum unread = sum of topic unreads ----------
-- Same shape as the live v43 get_dialogs_full; only the forum
-- unread_count and the per-member forum view fields change.
create or replace function public.get_dialogs_full()
returns jsonb language sql stable security definer
set search_path = public as $$
  select coalesce(
           jsonb_agg(d order by (d->>'is_pinned')::boolean desc,
                                d->>'last_message_at' desc nulls last),
           '[]'::jsonb)
  from (
    select jsonb_build_object(
      'chat', to_jsonb(c) || jsonb_build_object(
        '_linked_community_id',
          public.community_peer_community('chat', c.id),
        '_collapsed', coalesce((select cc.collapsed
                                  from public.community_collapsed cc
                                 where cc.community_id = c.id
                                   and cc.user_id = auth.uid()), false),
        '_participants_count', (select count(*)
                                  from public.chat_members m
                                 where m.chat_id = c.id
                                   and m.role <> 'banned')),
      'linked_community', case
        when public.community_peer_community('chat', c.id) is not null
          then public.community_chat_json(
                 public.community_peer_community('chat', c.id), auth.uid())
        when c.bot_id is not null
         and public.community_peer_community('bot', c.bot_id) is not null
          then public.community_chat_json(
                 public.community_peer_community('bot', c.bot_id), auth.uid())
        end,
      'bot_linked_community_id', case when c.bot_id is not null
        then public.community_peer_community('bot', c.bot_id) end,
      'members', coalesce((select jsonb_agg(jsonb_build_object(
          'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
          'is_muted', m.is_muted, 'is_pinned', m.is_pinned,
          'is_archived', m.is_archived,
          'folder_id', m.folder_id, 'draft_text', m.draft_text,
          'custom_title', m.custom_title,
          'view_forum_as_messages', m.view_forum_as_messages,
          'forum_tabs', m.forum_tabs, 'forum_sidebar', m.forum_sidebar,
          'admin_rights', coalesce(m.admin_rights, '{}'::jsonb),
          'banned_rights', coalesce(m.banned_rights, '{}'::jsonb),
          'last_read_message_id', m.last_read_message_id,
          'last_read_seq', (select lm.seq from public.messages lm
                             where lm.id = m.last_read_message_id),
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id = m.user_id)))
        from public.chat_members m where m.chat_id = c.id
          and (c.type <> 'community' or m.user_id = auth.uid()
               or m.role in ('owner','admin'))), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id = c.id and lm.deleted_at is null
          and (lm.scheduled_at is null or lm.scheduled_at <= now())
        order by lm.seq desc limit 1),
      'unread_count', case when c.type = 'forum' then
        (select count(*) from public.messages m
          left join public.forum_topic_members tm
            on tm.topic_id = m.topic_id and tm.user_id = auth.uid()
          where m.chat_id = c.id and m.deleted_at is null
            and m.kind <> 'service'
            and (m.sender_id is null or m.sender_id <> auth.uid())
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and m.seq > greatest(coalesce(tm.last_read_seq, 0),
                                 cm.joined_seq))
        else
        (select count(*) from public.messages m
          where m.chat_id = c.id and m.sender_id <> auth.uid()
            and m.deleted_at is null
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and (cm.last_read_at is null or m.created_at > cm.last_read_at))
        end,
      'unread_mentions_count',
        (select count(*) from public.messages m
          left join public.forum_topic_members tm
            on tm.topic_id = m.topic_id and tm.user_id = auth.uid()
          where m.chat_id = c.id and m.deleted_at is null
            and m.kind <> 'service'
            and (m.sender_id is null or m.sender_id <> auth.uid())
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and case when c.type = 'forum'
                     then m.seq > greatest(coalesce(tm.last_read_seq, 0),
                                           coalesce(tm.mentions_read_seq, 0),
                                           cm.joined_seq)
                     else cm.last_read_at is null
                          or m.created_at > cm.last_read_at end
            and (exists (select 1 from jsonb_array_elements(
                           coalesce(m.entities, '[]'::jsonb)) e
                          where e ->> 'type' = 'mention_name'
                            and e ->> 'user_id' = auth.uid()::text)
                 or exists (select 1 from public.messages r
                             where r.id = m.reply_to_id
                               and r.sender_id = auth.uid()))),
      'unread_reactions_count',
        (select count(*) from public.message_reactions mr
          join public.messages m on m.id = mr.message_id
          left join public.forum_topic_members tm
            on tm.topic_id = m.topic_id and tm.user_id = auth.uid()
          where m.chat_id = c.id and m.sender_id = auth.uid()
            and mr.user_id <> auth.uid()
            and mr.id > coalesce(tm.reactions_read_id, 0)
            and (c.type = 'forum' or cm.last_read_at is null
                 or mr.created_at > cm.last_read_at)),
      'unread_poll_votes_count',
        (select count(*) from public.poll_votes pv
          join public.polls p on p.id = pv.poll_id
          join public.messages m on m.id = p.message_id
          left join public.forum_topic_members tm
            on tm.topic_id = m.topic_id and tm.user_id = auth.uid()
          where m.chat_id = c.id and m.sender_id = auth.uid()
            and pv.user_id <> auth.uid()
            and pv.id > coalesce(tm.votes_read_id, 0)
            and (c.type = 'forum' or cm.last_read_at is null
                 or pv.created_at > cm.last_read_at)),
      'is_pinned', cm.is_pinned, 'is_archived', cm.is_archived,
      'is_muted', cm.is_muted,
      'folder_id', cm.folder_id, 'draft_text', cm.draft_text,
      'is_unread_marked', cm.is_unread_marked,
      'last_read_message_id', cm.last_read_message_id,
      'last_read_seq', (select lm.seq from public.messages lm
                         where lm.id = cm.last_read_message_id),
      'read_outbox_seq', greatest(
        coalesce((select max(lm.seq)
                    from public.chat_members om
                    join public.messages lm
                      on lm.id = om.last_read_message_id
                   where om.chat_id = c.id
                     and om.user_id <> auth.uid()
                     and not (c.type = 'direct'
                              and public.flash_hide_read_marks(om.user_id))),
                 0),
        coalesce((select max(m.seq)
                    from public.messages m
                   where c.bot_id is not null
                     and m.chat_id = c.id
                     and m.sender_id = auth.uid()
                     and exists (select 1 from public.messages b
                                  where b.chat_id = c.id
                                    and b.sender_bot_id is not null
                                    and b.seq > m.seq)),
                 0)),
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
      and cm.role <> 'banned'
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
$$;
revoke all on function public.get_dialogs_full() from public, anon;
grant execute on function public.get_dialogs_full() to authenticated;

-- Bots in forum/megagroup chats: group bot updates only fired for
-- basic group/channel, so a bot added to a forum never saw topic
-- messages and could not reply in-thread.
create or replace function public.enqueue_group_bot_updates()
returns trigger language plpgsql security definer set search_path = public as $$
declare v_chat public.chats%rowtype; v_from public.profiles%rowtype; r record;
begin
  if new.scheduled_at is not null and new.scheduled_at > now() then return new; end if;
  if new.sender_id is null or new.deleted_at is not null then return new; end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type not in ('group','channel','megagroup','forum') then return new; end if;
  select * into v_from from public.profiles where id = new.sender_id;
  for r in select b.* from public.bot_chat_members m
             join public.bots b on b.id = m.bot_id
            where m.chat_id = new.chat_id and b.is_active
              and b.deleted_at is null
              and (b.suspended_until is null or b.suspended_until <= now())
  loop
    if not r.can_read_all_group_messages
       and coalesce(new.text, '') !~ '^/'
       and position('@' || r.username in lower(coalesce(new.text, ''))) = 0
       and new.reply_to_id is null then
      continue;
    end if;
    insert into public.bot_updates(bot_id, update) values (r.id,
      jsonb_build_object('message', jsonb_build_object(
        'message_id', abs(hashtext(new.id::text))::bigint,
        'message_uuid', new.id,
        'message_thread_id', case when new.topic_seq > 1
                                  then new.topic_seq end,
        'is_topic_message', coalesce(new.topic_seq, 0) > 1,
        'from', jsonb_build_object('id', v_from.numeric_id, 'is_bot', false,
          'first_name', coalesce(v_from.first_name, v_from.display_name, ''),
          'username', v_from.username),
        'chat', jsonb_build_object('id', v_chat.numeric_id,
          'type', case v_chat.type when 'channel' then 'channel' else 'supergroup' end,
          'is_forum', v_chat.type = 'forum',
          'title', v_chat.title, 'username', v_chat.username),
        'date', extract(epoch from new.created_at)::bigint,
        'text', new.text)));
  end loop;
  return new;
end $$;

-- Verify after applying:
--   select column_name from information_schema.columns
--    where table_schema='public' and table_name='messages'
--      and column_name in ('topic_id','topic_seq');
--   select proname from pg_proc where pronamespace='public'::regnamespace
--     and proname like 'flash_topic%' or proname = 'flash_forum_topics'
--     or proname = 'flash_replies' order by 1;
