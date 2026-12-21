-- Telegram-own-server v38: member labels / sender identity / message order.
-- Target ONLY the Telegram Supabase project iupoiaczrjmuuiqawziy.
-- Never apply to Cipher, CodeFlash, or Flash League projects.
-- Non-destructive: adds messages.seq, heals literal 'null'/'undefined'
-- label/name values to real NULL/empty, and refreshes get_dialogs_full.
--
-- Root causes fixed (device screenshots 2026-12-21):
--  * custom_title NULL reached the client and org.json rendered it as
--    the literal chip "null" in group profile member lists.
--  * Megagroup messages were flagged as channel posts client-side
--    (group-title header + Owner, sender signature footer).
--  * Message TL ids were UUID hashes: original screens sort history
--    by id, so channel history showed 4:46 / 2:39 / 4:46, and some
--    hash ids fell in the ephemeral id range ("Only visible to @").
-- messages.seq is the monotonic TL message id from now on.

begin;

-- ---------- 1) monotonic message sequence ----------
alter table public.messages add column if not exists seq bigint;

-- Backfill existing rows in true chronological order (created_at, then
-- uuid as a stable tiebreak for same-instant rows).
with ordered as (
  select id,
         row_number() over (order by created_at asc, id asc) as rn
  from public.messages
  where seq is null
), base as (
  select coalesce(max(seq), 0) as max_seq from public.messages
)
update public.messages m
   set seq = base.max_seq + ordered.rn
  from ordered, base
 where m.id = ordered.id;

create sequence if not exists public.messages_seq_seq;
select setval('public.messages_seq_seq',
              coalesce((select max(seq) from public.messages), 0) + 1,
              false);

alter table public.messages
  alter column seq set default nextval('public.messages_seq_seq');
alter table public.messages alter column seq set not null;

create unique index if not exists messages_seq_uidx
  on public.messages(seq);
create index if not exists messages_chat_seq_idx
  on public.messages(chat_id, seq desc);
create index if not exists messages_thread_seq_idx
  on public.messages(thread_root_id, seq asc)
  where thread_root_id is not null;

-- seq is identity: never rewritten by edits (owner included).
create or replace function public.guard_message_update()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  new.seq := old.seq;
  if not public.is_owner_or_admin() then
    new.chat_id := old.chat_id;
    new.sender_id := old.sender_id;
    new.created_at := old.created_at;
    new.views_count := old.views_count;
  end if;
  if new.text is distinct from old.text and new.deleted_at is null then
    new.edited_at := now();
  end if;
  return new;
end $$;
drop trigger if exists guard_message_update on public.messages;
create trigger guard_message_update before update on public.messages
  for each row execute function public.guard_message_update();

-- ---------- 2) heal literal null/undefined labels and names ----------
update public.chat_members
   set custom_title = null
 where custom_title is not null
   and (btrim(custom_title) = ''
        or lower(btrim(custom_title)) in ('null', 'undefined'));

do $$
begin
  if not exists (
    select 1 from pg_constraint
     where conname = 'chat_members_custom_title_clean'
       and conrelid = 'public.chat_members'::regclass
  ) then
    alter table public.chat_members
      add constraint chat_members_custom_title_clean
      check (custom_title is null
             or (btrim(custom_title) <> ''
                 and lower(btrim(custom_title))
                     not in ('null', 'undefined')));
  end if;
end $$;

update public.profiles set first_name = ''
 where lower(btrim(first_name)) in ('null', 'undefined');
update public.profiles set last_name = ''
 where lower(btrim(last_name)) in ('null', 'undefined');
update public.profiles set display_name = ''
 where lower(btrim(display_name)) in ('null', 'undefined');
update public.profiles set username = null
 where username is not null
   and lower(btrim(username)) in ('null', 'undefined', '');

update public.chats set title = ''
 where lower(btrim(title)) in ('null', 'undefined');
update public.chats set username = null
 where username is not null
   and lower(btrim(username)) in ('null', 'undefined', '');

update public.bots set display_name = ''
 where lower(btrim(display_name)) in ('null', 'undefined');

-- ---------- 3) dialogs: member labels + seq-ordered preview ----------
-- Based on v32 get_dialogs_full, plus:
--  * members carry custom_title/admin_rights (sender label, anonymous
--    admin, my role) so bubbles/previews are exact without a reload;
--  * last_message is the highest-seq message (true latest), and
--    last_read_seq lets the client place the read marker by seq;
--  * unread counts by seq after the last-read message when known.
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
          'custom_title', m.custom_title,
          'admin_rights', coalesce(m.admin_rights, '{}'::jsonb),
          'banned_rights', coalesce(m.banned_rights, '{}'::jsonb),
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id = m.user_id)))
        from public.chat_members m where m.chat_id = c.id), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id = c.id and lm.deleted_at is null
        order by lm.seq desc limit 1),
      'unread_count', (select count(*) from public.messages m
        where m.chat_id = c.id and m.sender_id <> auth.uid()
          and m.deleted_at is null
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
          where m.chat_id = c.id and m.deleted_at is null),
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
                       where m.chat_id = c.id and m.deleted_at is null))
  ) s
$function$;

revoke all on function public.get_dialogs_full() from public, anon;
grant execute on function public.get_dialogs_full() to authenticated;

commit;
