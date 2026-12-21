-- v43 read receipts truth (integrator applies before build; NOT applied
-- by the receipts worker).
--
-- Root causes fixed server-side:
--  * get_dialogs_full never returned the RECIPIENT's read marker, so the
--    client faked read_outbox_max_id from the viewer's own top message
--    (false two ticks with the recipient last seen long ago). Now it
--    returns read_outbox_seq (highest seq another member has read;
--    direct = the recipient, group = at least one reader, matching
--    original tick semantics) and each member's last_read_seq.
--    Bot chats have no second member row: the bot's reply after my
--    message is its read receipt, derived here.
--  * Hide-read-marks (global privacy) is honoured for direct chats:
--    a recipient who hides read marks does not advance the sender's
--    outbox marker and their read date stays private.
--  * mark_read was not monotonic (an older max_id regressed the
--    marker), did not validate the message belongs to the chat, and
--    wrote a receipt only for the exact max message, so read-by /
--    read-date for earlier messages had no truthful time.
--  * message_receipts had no content_read_at, so voice/video-note
--    played state (original readMessageContents) could not be stored.
--  * flash_message_readers backs the original long-press headers
--    (private read date + group read-by) with privacy enforcement and
--    the original 7-day group read-by window. Both requests were
--    unhandled client-side ("Unknown error" header + error banner).

begin;

alter table public.message_receipts
  add column if not exists content_read_at timestamptz;

create or replace function public.flash_hide_read_marks(p_user uuid)
returns boolean
language sql stable security definer set search_path = public as $$
  select coalesce(
    (select (us.privacy ->> 'hide_read_marks')::boolean
       from public.user_settings us where us.user_id = p_user),
    false)
$$;

revoke all on function public.flash_hide_read_marks(uuid) from public, anon;
-- Internal helper only (called from security-definer functions below).
revoke all on function public.flash_hide_read_marks(uuid) from authenticated;

-- ---------- dialogs: real outbox marker ----------
-- Based on the v38 labels get_dialogs_full (live), plus members'
-- last_read_message_id/last_read_seq and the read_outbox_seq aggregate.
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
          'last_read_message_id', m.last_read_message_id,
          'last_read_seq', (select lm.seq from public.messages lm
                             where lm.id = m.last_read_message_id),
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
$function$;

revoke all on function public.get_dialogs_full() from public, anon;
grant execute on function public.get_dialogs_full() to authenticated;

-- ---------- mark_read: monotonic, validated, receipts for the range ----------
create or replace function public.mark_read(p_chat uuid, p_message uuid)
returns void
language plpgsql security definer set search_path = public as $$
declare
  v_seq bigint;
  v_current_seq bigint;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not a member';
  end if;
  select m.seq into v_seq
    from public.messages m
   where m.id = p_message and m.chat_id = p_chat
     and m.deleted_at is null;
  if v_seq is null then
    raise exception 'MSG_ID_INVALID';
  end if;
  select lm.seq into v_current_seq
    from public.chat_members cm
    left join public.messages lm on lm.id = cm.last_read_message_id
   where cm.chat_id = p_chat and cm.user_id = auth.uid();
  -- Monotonic: scrolling up / a stale max_id never regresses the marker
  -- (regression resurrected unread badges and un-read the sender's ticks).
  if v_current_seq is not null and v_current_seq >= v_seq then
    return;
  end if;
  update public.chat_members
     set last_read_message_id = p_message, last_read_at = now(),
         last_delivered_message_id = p_message, last_delivered_at = now()
   where chat_id = p_chat and user_id = auth.uid();
  -- Receipts for every message up to the marker (bounded to the
  -- original read-by/read-date window plus the target itself), keeping
  -- the FIRST read time: read-by and read-date stay truthful for
  -- earlier messages, not only the exact max message.
  insert into public.message_receipts(
      message_id, chat_id, user_id, delivered_at, read_at)
  select m.id, p_chat, auth.uid(), now(), now()
    from public.messages m
   where m.chat_id = p_chat
     and m.seq <= v_seq
     and m.deleted_at is null
     and (m.sender_id is null or m.sender_id <> auth.uid())
     and (m.created_at > now() - interval '8 days' or m.id = p_message)
  on conflict (message_id, user_id) do update
     set delivered_at = coalesce(public.message_receipts.delivered_at, now()),
         read_at = coalesce(public.message_receipts.read_at, now());
end $$;

revoke all on function public.mark_read(uuid, uuid) from public, anon;
grant execute on function public.mark_read(uuid, uuid) to authenticated;

-- ---------- readers of one message (long-press headers) ----------
create or replace function public.flash_message_readers(
    p_chat uuid, p_message uuid)
returns jsonb
language plpgsql stable security definer set search_path = public as $$
declare
  v_chat public.chats;
  v_seq bigint;
  v_created timestamptz;
  v_other uuid;
  v_last_seen text;
  v_restricted boolean := false;
  v_readers jsonb;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'PEER_ID_INVALID';
  end if;
  select * into v_chat from public.chats where id = p_chat;
  select m.seq, m.created_at into v_seq, v_created
    from public.messages m
   where m.id = p_message and m.chat_id = p_chat
     and m.deleted_at is null;
  if v_seq is null then
    raise exception 'MSG_ID_INVALID';
  end if;

  if v_chat.type = 'direct' and v_chat.bot_id is null then
    select cm.user_id into v_other
      from public.chat_members cm
     where cm.chat_id = p_chat and cm.user_id <> auth.uid()
     limit 1;
    if v_other is not null then
      if public.flash_hide_read_marks(v_other) then
        v_restricted := true;
      else
        select us.privacy ->> 'last_seen'
          into v_last_seen
          from public.user_settings us where us.user_id = v_other;
        -- No stored choice = original default (everybody); an explicit
        -- contacts/nobody choice in Settings is respected above.
        v_last_seen := coalesce(v_last_seen, 'everyone');
        if v_last_seen = 'nobody'
           or (v_last_seen = 'contacts' and not exists (
                 select 1 from public.contacts ct
                  where ct.owner_id = v_other
                    and ct.contact_id = auth.uid())) then
          -- Read DATE is private (ticks still show, as in original).
          v_restricted := true;
        end if;
      end if;
    end if;
  end if;

  -- Original group read-by window: 7 days.
  if v_chat.type in ('group', 'megagroup', 'forum')
     and v_created < now() - interval '7 days' then
    return jsonb_build_object('readers', '[]'::jsonb,
                              'privacy_restricted', false);
  end if;
  if v_restricted then
    return jsonb_build_object('readers', '[]'::jsonb,
                              'privacy_restricted', true);
  end if;

  select coalesce(jsonb_agg(jsonb_build_object(
           'user_id', r.user_id, 'read_at', r.read_at)
           order by r.read_at), '[]'::jsonb)
    into v_readers
    from (
      select cm.user_id,
             coalesce(
               (select mr.read_at from public.message_receipts mr
                 where mr.message_id = p_message
                   and mr.user_id = cm.user_id),
               cm.last_read_at) as read_at
        from public.chat_members cm
        join public.messages lm on lm.id = cm.last_read_message_id
       where cm.chat_id = p_chat
         and cm.user_id <> auth.uid()
         and lm.seq >= v_seq
         and not (v_chat.type = 'direct'
                  and public.flash_hide_read_marks(cm.user_id))
    ) r
   where r.read_at is not null;

  return jsonb_build_object('readers', v_readers,
                            'privacy_restricted', false);
end $$;

revoke all on function public.flash_message_readers(uuid, uuid)
  from public, anon;
grant execute on function public.flash_message_readers(uuid, uuid)
  to authenticated;

commit;
