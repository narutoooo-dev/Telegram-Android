CREATE OR REPLACE FUNCTION public.get_dialogs_full_ad_impl()
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
with me as (select auth.uid() as uid),
my as (
  select cm.*, c.type as c_type, c.bot_id as c_bot_id, (to_jsonb(c) || jsonb_build_object('usernames', public.flash_usernames_json(null, c.id, c.owner_id = (select uid from me)), '_boost_level', coalesce((public.flash_boost_level(c.id)->>'level')::int,0), '_boosts', public.flash_boost_count(c.id))) as chat_json,
         c.last_message_at as c_last_message_at, c.created_at as c_created_at, c.id as cid,
         greatest(coalesce(cm.last_read_seq,0),
                  coalesce((select lm.seq from public.messages lm
                             where lm.id = cm.last_read_message_id),0)) as read_seq
    from public.chat_members cm
    join public.chats c on c.id = cm.chat_id
   where cm.user_id = (select uid from me) and cm.role <> 'banned'
     and (c.type <> 'direct' or cm.is_pinned or cm.is_archived or cm.is_unread_marked
          or coalesce(cm.draft_text,'') <> ''
          or exists (select 1 from public.messages m
                      where m.chat_id = c.id and m.deleted_at is null
                        and not exists (select 1 from public.message_deletions md
                                         where md.message_id = m.id
                                           and md.user_id = (select uid from me))
                        and (m.scheduled_at is null or m.scheduled_at <= now())))
),
comm as (
  select my.cid,
         public.community_peer_community('chat', my.cid) as linked_id,
         case when my.c_bot_id is not null
              then public.community_peer_community('bot', my.c_bot_id) end as bot_linked_id,
         coalesce((select cc.collapsed from public.community_collapsed cc
                    where cc.community_id = my.cid
                      and cc.user_id = (select uid from me)), false) as collapsed,
         (select count(*) from public.chat_members m
           where m.chat_id = my.cid and m.role <> 'banned') as participants
    from my
),
members_agg as (
  select m.chat_id,
         jsonb_agg(jsonb_build_object(
           'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
           'is_muted', m.is_muted, 'is_pinned', m.is_pinned,
           'is_archived', m.is_archived, 'folder_id', m.folder_id,
           'draft_text', m.draft_text, 'custom_title', m.custom_title,
           'view_forum_as_messages', m.view_forum_as_messages,
           'forum_tabs', m.forum_tabs, 'forum_sidebar', m.forum_sidebar,
           'admin_rights', coalesce(m.admin_rights,'{}'::jsonb),
           'banned_rights', coalesce(m.banned_rights,'{}'::jsonb),
           'last_read_message_id', m.last_read_message_id,
           'last_read_seq', greatest(coalesce(m.last_read_seq,0), coalesce(lm.seq,0)),
           'profile', case when p.id is null then null
                           else ((to_jsonb(p) - 'phone_hash' - 'recovery_email' - 'recovery_email_verified_at' - 'restriction_reason' - 'fallback_avatar_url')
                             || jsonb_build_object('avatar_url',
                                  case when public.flash_privacy_allows(p.id, 'photo') then p.avatar_url
                                       when public.flash_public_photo_enabled() then p.fallback_avatar_url
                                       else null end,
                                'usernames', public.flash_usernames_json(p.id, null, p.id = (select uid from me)))) end)) as members
    from public.chat_members m
    join my on my.cid = m.chat_id
    left join public.messages lm on lm.id = m.last_read_message_id
    left join public.profiles p on p.id = m.user_id
   where my.c_type <> 'community' or m.user_id = (select uid from me)
      or m.role in ('owner','admin')
   group by m.chat_id
),
vis as (
  select m.* from public.messages m
   join my on my.cid = m.chat_id
  where m.deleted_at is null
    and not exists (select 1 from public.message_deletions md
                     where md.message_id = m.id and md.user_id = (select uid from me))
    and (m.scheduled_at is null or m.scheduled_at <= now())
),
last_msg as (
  select distinct on (chat_id) chat_id, to_jsonb(vis) as lm, created_at
    from vis order by chat_id, seq desc
),
counts as (
  select my.cid,
    count(*) filter (where
      case when my.c_type = 'forum'
           then vis.kind <> 'service'
                and (vis.sender_id is null or vis.sender_id <> (select uid from me))
                and vis.seq > greatest(coalesce(tm.last_read_seq,0), my.joined_seq)
           else vis.kind <> 'service'
                and (vis.sender_id is null or vis.sender_id <> (select uid from me))
                and vis.seq > greatest(my.read_seq, coalesce(my.joined_seq,0)) end
    ) as unread_count,
    count(*) filter (where
      vis.kind <> 'service'
      and (vis.sender_id is null or vis.sender_id <> (select uid from me))
      and case when my.c_type = 'forum'
               then vis.seq > greatest(coalesce(tm.last_read_seq,0),
                                       coalesce(tm.mentions_read_seq,0), my.joined_seq)
               else vis.seq > greatest(my.read_seq, coalesce(my.joined_seq,0)) end
      and (exists (select 1 from jsonb_array_elements(coalesce(vis.entities,'[]'::jsonb)) e
                    where e->>'type' = 'mention_name'
                      and e->>'user_id' = (select uid::text from me))
           or exists (select 1 from public.messages r
                       where r.id = vis.reply_to_id
                         and r.sender_id = (select uid from me)))
    ) as unread_mentions_count,
    max(vis.created_at) as last_at
  from my
  left join vis on vis.chat_id = my.cid
  left join public.forum_topic_members tm
    on tm.topic_id = vis.topic_id and tm.user_id = (select uid from me)
  group by my.cid
),
react_counts as (
  select my.cid, count(mr.*) as n
    from my
    left join public.messages m on m.chat_id = my.cid and m.sender_id = (select uid from me)
         and m.deleted_at is null
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id and md.user_id = (select uid from me))
    left join public.message_reactions mr on mr.message_id = m.id
         and mr.user_id <> (select uid from me)
    left join public.forum_topic_members tm
      on tm.topic_id = m.topic_id and tm.user_id = (select uid from me)
   where mr.id is null
      or (mr.id > coalesce(tm.reactions_read_id,0)
          and (my.c_type = 'forum' or my.last_read_at is null
               or mr.created_at > my.last_read_at))
   group by my.cid
),
poll_counts as (
  select my.cid, count(pv.*) as n
    from my
    left join public.messages m on m.chat_id = my.cid and m.sender_id = (select uid from me)
         and m.deleted_at is null
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id and md.user_id = (select uid from me))
    left join public.polls p on p.message_id = m.id
    left join public.poll_votes pv on pv.poll_id = p.id
         and pv.user_id <> (select uid from me)
    left join public.forum_topic_members tm
      on tm.topic_id = m.topic_id and tm.user_id = (select uid from me)
   where pv.id is null
      or (pv.id > coalesce(tm.votes_read_id,0)
          and (my.c_type = 'forum' or my.last_read_at is null
               or pv.created_at > my.last_read_at))
   group by my.cid
),
outbox as (
  select my.cid,
    greatest(
      coalesce((select max(greatest(coalesce(om.last_read_seq,0), coalesce(lm.seq,0)))
                  from public.chat_members om
                  left join public.messages lm on lm.id = om.last_read_message_id
                 where om.chat_id = my.cid and om.user_id <> (select uid from me)
                   and not (my.c_type = 'direct'
                            and public.flash_hide_read_marks(om.user_id))), 0),
      coalesce((select max(m.seq) from public.messages m
                 where my.c_bot_id is not null and m.chat_id = my.cid
                   and m.sender_id = (select uid from me)
                   and exists (select 1 from public.messages b
                                where b.chat_id = my.cid
                                  and b.sender_bot_id is not null and b.seq > m.seq)), 0)
    ) as read_outbox_seq,
    my.read_seq as my_last_read_seq
  from my
),
pins as (
  select p.chat_id, count(*) as pinned_count, max(m.seq) as pinned_msg_id
    from public.pinned_messages p
    join public.messages m on m.id = p.message_id and m.chat_id = p.chat_id
   where m.deleted_at is null
   group by p.chat_id
)
select coalesce(jsonb_agg(d order by (d->>'is_pinned')::boolean desc,
                                     d->>'last_message_at' desc nulls last), '[]'::jsonb)
from (
  select jsonb_build_object(
    'chat', my.chat_json || jsonb_build_object(
      '_linked_community_id', comm.linked_id,
      '_collapsed', comm.collapsed,
      '_participants_count', comm.participants),
    'linked_community', case
      when comm.linked_id is not null
        then public.community_chat_json(comm.linked_id, (select uid from me))
      when comm.bot_linked_id is not null
        then public.community_chat_json(comm.bot_linked_id, (select uid from me)) end,
    'bot_linked_community_id', comm.bot_linked_id,
    'members', coalesce(ma.members, '[]'::jsonb),
    'last_message', lm.lm,
    'unread_count', coalesce(ct.unread_count,0),
    'unread_mentions_count', coalesce(ct.unread_mentions_count,0),
    'unread_reactions_count', coalesce(rc.n,0),
    'unread_poll_votes_count', coalesce(pc.n,0),
    'is_pinned', my.is_pinned, 'is_archived', my.is_archived, 'is_muted', my.is_muted,
    'folder_id', my.folder_id, 'draft_text', my.draft_text,
    'is_unread_marked', my.is_unread_marked,
    'last_read_message_id', my.last_read_message_id,
    'last_read_seq', ob.my_last_read_seq,
    'pinned_msg_id', coalesce(pn.pinned_msg_id,0),
    'pinned_count', coalesce(pn.pinned_count,0),
    'read_outbox_seq', ob.read_outbox_seq,
    'last_message_at', coalesce(ct.last_at, my.c_last_message_at, my.c_created_at)
  ) as d
  from my
  join comm on comm.cid = my.cid
  left join members_agg ma on ma.chat_id = my.cid
  left join last_msg lm on lm.chat_id = my.cid
  left join counts ct on ct.cid = my.cid
  left join react_counts rc on rc.cid = my.cid
  left join poll_counts pc on pc.cid = my.cid
  left join outbox ob on ob.cid = my.cid
  left join pins pn on pn.chat_id = my.cid
) s
$function$;
