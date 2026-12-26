-- Flash X round 2026-12-26: unique message views, Gram Earnings
-- withdraw to internal wallet, boost level in dialogs payload.
-- Original screens only; no data destruction.

create table if not exists public.message_views (
  message_id uuid not null references public.messages(id) on delete cascade,
  user_id uuid not null,
  created_at timestamptz not null default now(),
  primary key (message_id, user_id)
);
alter table public.message_views enable row level security;
-- No direct client access: flash_mark_views (security definer) is
-- the only path, so counts cannot be forged or enumerated.
revoke all on public.message_views from anon, authenticated;

create or replace function public.flash_mark_views(
  p_ids uuid[], p_increment boolean default true)
returns jsonb
language plpgsql security definer set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_id uuid; v_inserted boolean;
begin
  if v_me is null then raise exception 'not authenticated'; end if;
  if p_ids is null or array_length(p_ids,1) is null then
    return '[]'::jsonb;
  end if;
  if coalesce(p_increment,false) then
    for v_id in select unnest(p_ids) loop
      -- Only channel/megagroup/forum posts the viewer may read.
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
        get diagnostics v_inserted = row_count;
        if v_inserted then
          update public.messages
             set views_count = coalesce(views_count,0) + 1
           where id = v_id;
        end if;
      end if;
    end loop;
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

-- Gram Earnings: available Stars -> internal GRAM wallet, atomic.
create or replace function public.gram_earnings_status()
returns jsonb
language plpgsql stable security definer set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_bal bigint; v_held bigint;
  v_cfg jsonb := public.wallet_cfg(); v_rate bigint;
  v_overall bigint;
begin
  if v_me is null then raise exception 'not authenticated'; end if;
  select coalesce(balance,0), coalesce(held_balance,0)
    into v_bal, v_held
    from public.stars_balances where user_id = v_me;
  v_bal := coalesce(v_bal,0); v_held := coalesce(v_held,0);
  v_rate := coalesce((v_cfg->>'nano_per_star')::bigint, 1000000000);
  select coalesce(sum(delta),0) into v_overall
    from public.stars_ledger where user_id = v_me and delta > 0;
  v_overall := greatest(v_overall, v_bal + v_held);
  return jsonb_build_object(
    'available_nano', v_bal * v_rate,
    'current_nano', (v_bal + v_held) * v_rate,
    'overall_nano', v_overall * v_rate,
    'available_stars', v_bal,
    'held_stars', v_held,
    'nano_per_star', v_rate,
    'withdrawal_enabled',
      coalesce((v_cfg->>'enabled')::boolean, true)
      and coalesce((v_cfg->>'earnings_withdraw_enabled')::boolean, true),
    'min_stars', coalesce((v_cfg->>'earnings_min_stars')::bigint, 1),
    'fee_bps', coalesce((v_cfg->>'earnings_fee_bps')::int, 0));
end $function$;
revoke all on function public.gram_earnings_status() from public, anon;
grant execute on function public.gram_earnings_status() to authenticated;

create or replace function public.gram_earnings_withdraw(
  p_idempotency text)
returns jsonb
language plpgsql security definer set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_bal bigint; v_held bigint;
  v_cfg jsonb := public.wallet_cfg(); v_rate bigint;
  v_min bigint; v_fee_bps int; v_gross bigint; v_fee bigint;
  v_net bigint; v_wallet public.wallet_accounts; v_existing jsonb;
begin
  if v_me is null then raise exception 'not authenticated'; end if;
  if p_idempotency is null or p_idempotency = '' then
    raise exception 'idempotency_required';
  end if;
  -- Replay: same key returns the recorded result, never twice.
  select jsonb_build_object('ok', true, 'replayed', true,
           'wallet_balance', balance_after)
    into v_existing
    from public.wallet_ledger
   where user_id = v_me and idempotency_key = p_idempotency
     and kind = 'earnings_withdraw'
   limit 1;
  if v_existing is not null then return v_existing; end if;
  if not coalesce((v_cfg->>'enabled')::boolean, true)
     or not coalesce((v_cfg->>'earnings_withdraw_enabled')::boolean, true) then
    raise exception 'earnings_disabled';
  end if;
  v_rate := coalesce((v_cfg->>'nano_per_star')::bigint, 1000000000);
  v_min := coalesce((v_cfg->>'earnings_min_stars')::bigint, 1);
  v_fee_bps := coalesce((v_cfg->>'earnings_fee_bps')::int, 0);
  insert into public.stars_balances(user_id) values (v_me)
    on conflict (user_id) do nothing;
  select balance, held_balance into v_bal, v_held
    from public.stars_balances where user_id = v_me for update;
  if coalesce(v_bal,0) < v_min or coalesce(v_bal,0) <= 0 then
    raise exception 'available_balance_too_small';
  end if;
  perform public.wallet_ensure(v_me);
  select * into v_wallet from public.wallet_accounts
   where user_id = v_me for update;
  if v_wallet.frozen then raise exception 'wallet_frozen'; end if;
  v_gross := v_bal * v_rate;
  v_fee := (v_gross * v_fee_bps) / 10000;
  v_net := v_gross - v_fee;
  update public.stars_balances
     set balance = 0, updated_at = now() where user_id = v_me;
  insert into public.stars_ledger
    (user_id, delta, balance_after, kind, ref_type, idempotency_key,
     actor_id, note)
  values (v_me, -v_bal, 0, 'earnings_withdraw', 'wallet',
          p_idempotency, v_me, 'Gram Earnings to GRAM wallet');
  update public.wallet_accounts
     set balance = balance + v_net, updated_at = now()
   where user_id = v_me
   returning * into v_wallet;
  insert into public.wallet_ledger
    (user_id, delta, balance_after, kind, fee, idempotency_key, comment)
  values (v_me, v_net, v_wallet.balance, 'earnings_withdraw',
          v_fee, p_idempotency, 'Gram Earnings');
  perform public.admin_audit('earnings_withdraw', 'user', v_me::text,
    jsonb_build_object('stars', v_bal, 'gross_nano', v_gross,
      'fee_nano', v_fee, 'net_nano', v_net));
  return jsonb_build_object('ok', true, 'replayed', false,
    'stars', v_bal, 'gross_nano', v_gross, 'fee_nano', v_fee,
    'net_nano', v_net, 'wallet_balance', v_wallet.balance,
    'available_nano', 0,
    'current_nano', coalesce(v_held,0) * v_rate,
    'nano_per_star', v_rate);
end $function$;
revoke all on function public.gram_earnings_withdraw(text) from public, anon;
grant execute on function public.gram_earnings_withdraw(text) to authenticated;

-- Boost level/badge in dialogs payload (chat list/profile/search).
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
                           else (to_jsonb(p) - 'phone_hash' - 'recovery_email' - 'recovery_email_verified_at' - 'restriction_reason') || jsonb_build_object('usernames', public.flash_usernames_json(p.id, null, p.id = (select uid from me))) end)) as members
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
