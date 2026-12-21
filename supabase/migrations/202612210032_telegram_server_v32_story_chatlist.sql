-- v32: story upload STORY_SEND_FORBIDDEN + empty/Welcome chat list.
-- Project: Telegram own server (iupoiaczrjmuuiqawziy) ONLY.
-- Apply AFTER the merged v28-v31 set (themes/gifts/self-chat/admin).
-- Idempotent: safe to re-run; every statement is if-exists / or-replace.
--
-- ROOT CAUSE (story): the media upload succeeded (object landed in the
-- stories bucket), then the stories INSERT was rejected. The client
-- inserts through PostgREST with Prefer: return=representation, i.e.
-- INSERT ... RETURNING *. Postgres checks the SELECT policy on the new
-- row for RETURNING, and stories_read was can_view_story(id) -- a
-- function that SELECTs from stories itself. The just-inserted row is
-- not visible to that subquery's snapshot, so can_view_story returned
-- false and the whole insert failed with an RLS violation, which the
-- client mapped to STORY_SEND_FORBIDDEN. Proven in rollback simulation:
-- same insert without RETURNING succeeds, with RETURNING fails.
-- Fix: inline the visibility expression on the row's own columns (no
-- self-query), identical semantics to can_view_story. can_view_story
-- itself stays for story_views/story_reactions/storage/send_message,
-- where the story row already exists.
--
-- Same RETURNING trap, milder: chat_members members_read relied on
-- is_chat_member(chat_id) (self-query) and chats_read/messages_read had
-- no own-row term. Add user_id/owner_id/sender_id = auth.uid() terms so
-- inserting your own membership/chat/message with RETURNING cannot be
-- rejected by the select policy. No widening beyond rows you own.

-- Columns first (function bodies below reference is_unread_marked, which
-- arrives with merged v30; add-if-not-exists keeps this file standalone).
alter table public.chat_members
  add column if not exists is_unread_marked boolean not null default false;
alter table public.stories
  add column if not exists caption_entities jsonb not null default '[]'::jsonb;
alter table public.stories
  add column if not exists media_areas jsonb not null default '[]'::jsonb;

-- 'nobody' privacy: the client parses TL_inputPrivacyValueDisallowAll to
-- 'nobody' and toStory/privacyRule already handle it, but the check
-- constraint never allowed it, so a Nobody story always failed insert.
alter table public.stories drop constraint if exists stories_privacy_check;
alter table public.stories add constraint stories_privacy_check
  check (privacy = any (array['everyone','contacts','close_friends',
                              'selected','nobody']));

-- Retry idempotency: original Try Again re-sends the same random_id.
create unique index if not exists stories_author_random_uidx
  on public.stories (author_id, random_id)
  where random_id is not null and random_id <> 0;

-- Contacts check must be SECURITY DEFINER (like can_view_story was):
-- contacts RLS is owner-only, so an inline exists() in the policy runs
-- as the viewer and never sees the author's contact rows -- contacts /
-- close-friends stories would be invisible to the second account.
-- Proven in rollback simulation (user3 saw 1 of 3 expected stories).
create or replace function public.story_privacy_contact(
  p_author uuid, p_close_only boolean)
returns boolean
language sql
stable security definer
set search_path to 'public'
as $function$
  select exists (
    select 1 from public.contacts c
     where c.owner_id = p_author
       and c.contact_id = auth.uid()
       and (not p_close_only or c.is_close_friend))
$function$;
revoke all on function public.story_privacy_contact(uuid, boolean)
  from public, anon;
grant execute on function public.story_privacy_contact(uuid, boolean)
  to authenticated;

-- Inline stories_read (see header). Mirrors can_view_story exactly:
-- author, platform owner/admin, channel members, or privacy rules with
-- expiry/pinned and disallow list. Contacts/close-friends subqueries
-- read contacts, not stories, so RETURNING sees the new row's columns.
drop policy if exists stories_read on public.stories;
create policy stories_read on public.stories
  for select to authenticated
  using (
    author_id = auth.uid()
    or public.is_owner_or_admin()
    or (chat_id is not null and public.can_read_chat(chat_id)
        and (expires_at > now() or is_pinned))
    or ((expires_at > now() or is_pinned)
        and not (auth.uid() = any (privacy_disallow_users))
        and (privacy = 'everyone'
             or auth.uid() = any (privacy_allow_users)
             or (privacy = 'contacts'
                 and public.story_privacy_contact(author_id, false))
             or (privacy = 'close_friends'
                 and public.story_privacy_contact(author_id, true))))
  );

-- Story insert: own story, or channel/group story as chat admin; banned
-- or send-restricted accounts cannot post (canSendStory mirrors this).
drop policy if exists stories_insert_own on public.stories;
create policy stories_insert_own on public.stories
  for insert to authenticated
  with check (
    author_id = auth.uid()
    and (chat_id is null or public.is_chat_admin(chat_id))
    and not exists (
      select 1 from public.profiles p
       where p.id = auth.uid()
         and (p.is_banned
              or not p.restrict_can_send
              or (p.restricted_until is not null
                  and p.restricted_until > now())))
  );

-- Own-row RETURNING terms (see header).
drop policy if exists members_read on public.chat_members;
create policy members_read on public.chat_members
  for select to authenticated
  using (
    user_id = auth.uid()
    or public.is_chat_member(chat_id)
    or public.is_owner_or_admin()
    or exists (select 1 from public.chats c
                where c.id = chat_members.chat_id and c.is_public)
  );

drop policy if exists chats_read on public.chats;
create policy chats_read on public.chats
  for select to authenticated
  using (
    owner_id = auth.uid()
    or is_public
    or public.is_chat_member(id)
    or public.is_owner_or_admin()
  );

drop policy if exists messages_read on public.messages;
create policy messages_read on public.messages
  for select to authenticated
  using (
    sender_id = auth.uid()
    or public.is_chat_member(chat_id)
    or public.is_owner_or_admin()
    or exists (select 1 from public.chats c
                where c.id = messages.chat_id
                  and c.is_public and c.type = 'channel')
  );

-- get_dialogs_full v2:
--  * last_message_at falls back to the last message / chat creation, so
--    a group/channel with no message yet still sorts and renders instead
--    of looking like an empty epoch dialog.
--  * last_read_message_id + is_archived + is_unread_marked are returned
--    (client maps archived -> folder 1, read max -> read_inbox_max_id).
--  * member profile strips phone_hash/recovery_email (unchanged).
--  * empty direct chats stay hidden until message/draft/pin/unread-mark
--    (merged v30 behaviour, plus unread-mark/archived so a marked or
--    archived Saved/contact dialog is not lost).
create or replace function public.get_dialogs_full()
returns jsonb
language sql
stable security definer
set search_path to 'public'
as $function$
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
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id = m.user_id)))
        from public.chat_members m where m.chat_id = c.id), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id = c.id and lm.deleted_at is null
        order by lm.created_at desc limit 1),
      'unread_count', (select count(*) from public.messages m
        where m.chat_id = c.id and m.sender_id <> auth.uid()
          and m.deleted_at is null
          and (cm.last_read_at is null or m.created_at > cm.last_read_at)),
      'is_pinned', cm.is_pinned, 'is_archived', cm.is_archived,
      'is_muted', cm.is_muted,
      'folder_id', cm.folder_id, 'draft_text', cm.draft_text,
      'is_unread_marked', cm.is_unread_marked,
      'last_read_message_id', cm.last_read_message_id,
      'last_message_at', coalesce(
        c.last_message_at,
        (select max(m.created_at) from public.messages m
          where m.chat_id = c.id and m.deleted_at is null),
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
                       where m.chat_id = c.id and m.deleted_at is null))
  ) s
$function$;

revoke all on function public.get_dialogs_full() from public, anon;
grant execute on function public.get_dialogs_full() to authenticated;
