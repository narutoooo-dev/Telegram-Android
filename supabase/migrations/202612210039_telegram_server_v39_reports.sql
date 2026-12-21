-- v39: reports end-to-end (Naruto: "الابلاغ مبيوصلش للادمن").
-- Telegram Supabase project iupoiaczrjmuuiqawziy ONLY. NOT applied by the
-- staging agent; apply as a named migration. The client already works
-- before this lands (direct insert with the exact live columns); this
-- migration adds the validated submit_report RPC + reported-context
-- snapshot, the missing target types/categories, the extended Admin
-- report actions, per-user warnings, and appointed-admin privacy
-- (no private messages/stories beyond the reported context).
-- No destructive SQL: no table/column/data is dropped; check
-- constraints are widened, policies are tightened for admins only.

-- ---------- schema widening ----------
alter table public.reports
  add column if not exists context jsonb not null default '{}'::jsonb;

alter table public.reports drop constraint if exists reports_target_type_check;
alter table public.reports add constraint reports_target_type_check
  check (target_type = any (array['user','chat','message','bot','gift',
    'username','story','sticker','reaction','photo']));

alter table public.reports drop constraint if exists reports_category_check;
alter table public.reports add constraint reports_category_check
  check (category = any (array['spam','scam','fake','violence',
    'child_safety','copyright','impersonation','pornography',
    'illegal_drugs','personal_details','geo_irrelevant','other']));

create index if not exists reports_status_created_idx
  on public.reports (status, created_at desc);
create index if not exists reports_reporter_created_idx
  on public.reports (reporter_id, created_at desc);

-- Per-user warning record (Admin "warn" action). Readable by the warned
-- user and by owner/admins; written only by admin_report_action.
create table if not exists public.user_warnings (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  report_id uuid references public.reports(id) on delete set null,
  message text not null default '',
  created_by uuid references public.profiles(id) on delete set null,
  created_at timestamptz not null default now(),
  acknowledged_at timestamptz
);
alter table public.user_warnings enable row level security;
drop policy if exists user_warnings_read on public.user_warnings;
create policy user_warnings_read on public.user_warnings
  for select using (user_id = auth.uid() or public.is_owner_or_admin());

-- ---------- appointed-admin privacy ----------
-- Owner keeps full read; appointed admins no longer read every private
-- message/story. They moderate from the reported-context snapshot in
-- reports.context (and the embedded reported message row), which is
-- exactly the reported content and nothing beyond it.
drop policy if exists messages_read on public.messages;
create policy messages_read on public.messages
  for select using (
    sender_id = auth.uid()
    or public.is_chat_member(chat_id)
    or public.is_owner()
    or exists (select 1 from public.chats c
               where c.id = messages.chat_id and c.is_public
                 and c.type = 'channel')
    -- the single reported message, for the admin handling its report
    or (public.is_owner_or_admin() and exists (
          select 1 from public.reports r
          where r.target_message_id = messages.id)));

drop policy if exists stories_read on public.stories;
create policy stories_read on public.stories
  for select using (
    author_id = auth.uid()
    or public.is_owner()
    or ((chat_id is not null) and public.can_read_chat(chat_id)
        and ((expires_at > now()) or is_pinned))
    or (((expires_at > now()) or is_pinned)
        and (not (auth.uid() = any (privacy_disallow_users)))
        and ((privacy = 'everyone')
             or (auth.uid() = any (privacy_allow_users))
             or ((privacy = 'contacts')
                 and public.story_privacy_contact(author_id, false))
             or ((privacy = 'close_friends')
                 and public.story_privacy_contact(author_id, true)))));

-- ---------- submit_report: validated, context snapshot, dedupe ----------
create or replace function public.submit_report(
  p_target_type text, p_target_user uuid, p_target_chat uuid,
  p_target_message uuid, p_target_ref text, p_category text,
  p_details text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare
  v_me uuid := auth.uid();
  v_type text := coalesce(p_target_type, 'user');
  v_cat text := coalesce(nullif(p_category, ''), 'other');
  v_details text := left(coalesce(p_details, ''), 2000);
  v_user uuid := p_target_user;
  v_chat uuid := p_target_chat;
  v_msg uuid := p_target_message;
  v_ref text := nullif(left(coalesce(p_target_ref, ''), 128), '');
  v_ctx jsonb := '{}'::jsonb;
  v_id uuid;
  v_existing uuid;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  if exists (select 1 from public.profiles
             where id = v_me and is_banned) then
    raise exception 'account_banned';
  end if;
  if v_type not in ('user','chat','message','bot','gift','username',
                    'story','sticker','reaction','photo') then
    raise exception 'bad_target_type';
  end if;
  if v_cat not in ('spam','scam','fake','violence','child_safety',
                   'copyright','impersonation','pornography',
                   'illegal_drugs','personal_details','geo_irrelevant',
                   'other') then
    v_cat := 'other';
  end if;
  -- Rate limit: 20 reports/hour/reporter (retries de-duplicated below).
  if (select count(*) from public.reports
      where reporter_id = v_me
        and created_at > now() - interval '1 hour') >= 20 then
    raise exception 'report_rate_limited';
  end if;

  -- Resolve + snapshot ONLY the reported context.
  if v_type in ('message','reaction') and v_msg is not null then
    select m.chat_id,
           case when m.sender_id = v_me then null else m.sender_id end,
           jsonb_build_object(
             'message_text', left(coalesce(m.text, ''), 1000),
             'media_kind', coalesce(m.kind, ''),
             'message_created_at', m.created_at,
             'sender_name', coalesce(sp.display_name, ''),
             'sender_username', coalesce(sp.username, ''),
             'chat_title', coalesce(c.title, ''),
             'chat_type', coalesce(c.type, ''))
      into v_chat, v_user, v_ctx
      from public.messages m
      left join public.profiles sp on sp.id = m.sender_id
      left join public.chats c on c.id = m.chat_id
     where m.id = v_msg;
    if not found then raise exception 'no_target_message'; end if;
    if v_user is null and v_chat is null then
      raise exception 'report_self';
    end if;
  elsif v_type = 'story' then
    select case when s.author_id = v_me then null else s.author_id end,
           s.chat_id,
           jsonb_build_object(
             'story_caption', left(coalesce(s.caption, ''), 1000),
             'media_kind', coalesce(s.kind, ''),
             'story_created_at', s.created_at,
             'sender_name', coalesce(sp.display_name, ''),
             'sender_username', coalesce(sp.username, ''),
             'chat_title', coalesce(c.title, ''),
             'chat_type', coalesce(c.type, ''))
      into v_user, v_chat, v_ctx
      from public.stories s
      left join public.profiles sp on sp.id = s.author_id
      left join public.chats c on c.id = s.chat_id
     where s.id::text = replace(coalesce(v_ref, ''), 'story:', '');
    if not found then raise exception 'no_target_story'; end if;
  elsif v_type = 'bot' then
    select jsonb_build_object('target_name', b.display_name,
                              'target_username', b.username)
      into v_ctx
      from public.bots b
     where b.id::text = v_ref or lower(b.username) = lower(coalesce(v_ref, ''));
    if not found then raise exception 'no_target_bot'; end if;
    v_user := null;
  elsif v_type = 'gift' then
    select jsonb_build_object('target_name', g.name,
                              'target_ref', g.slug)
      into v_ctx
      from public.gifts_catalog g
     where g.id::text = v_ref or g.slug = v_ref;
    if not found then raise exception 'gift_not_found'; end if;
  elsif v_type = 'sticker' then
    select jsonb_build_object('target_name', p.title,
                              'target_ref', p.slug)
      into v_ctx
      from public.sticker_packs p
     where p.id::text = v_ref or p.slug = v_ref
        or p.short_name = v_ref;
    if not found then raise exception 'no_target_sticker'; end if;
  elsif v_type = 'username' then
    v_ctx := jsonb_build_object('target_username', coalesce(v_ref, ''));
    if v_user is null and v_ref is not null then
      select id into v_user from public.profiles
       where lower(username) = lower(v_ref);
    end if;
  end if;

  if v_user is not null and v_ctx = '{}'::jsonb then
    select jsonb_build_object('target_name', p.display_name,
                              'target_username', p.username)
      into v_ctx from public.profiles p where p.id = v_user;
  end if;
  if v_chat is not null and v_ctx = '{}'::jsonb then
    select jsonb_build_object('chat_title', c.title,
                              'chat_type', c.type,
                              'target_username', c.username)
      into v_ctx from public.chats c where c.id = v_chat;
  end if;
  if v_user = v_me then v_user := null; end if;
  if v_user is null and v_chat is null and v_msg is null
     and v_ref is null then
    raise exception 'no_target';
  end if;

  -- Idempotent retry: same reporter/target/category still open < 24h.
  select id into v_existing from public.reports
   where reporter_id = v_me and target_type = v_type
     and category = v_cat and status in ('open','reviewing')
     and created_at > now() - interval '24 hours'
     and target_user_id is not distinct from v_user
     and target_chat_id is not distinct from v_chat
     and target_message_id is not distinct from
         (case when v_type = 'story' then null else v_msg end)
     and target_ref is not distinct from v_ref
   order by created_at desc limit 1;
  if v_existing is not null then
    return jsonb_build_object('id', v_existing, 'duplicate', true);
  end if;

  insert into public.reports(reporter_id, target_type, target_user_id,
      target_chat_id, target_message_id, target_ref, category, details,
      status, context)
  values (v_me, v_type, v_user, v_chat,
      case when v_type = 'story' then null else v_msg end,
      v_ref, v_cat, v_details, 'open', coalesce(v_ctx, '{}'::jsonb))
  returning id into v_id;
  return jsonb_build_object('id', v_id, 'duplicate', false);
end $function$;

revoke all on function public.submit_report(text, uuid, uuid, uuid, text,
  text, text) from public, anon;
grant execute on function public.submit_report(text, uuid, uuid, uuid,
  text, text, text) to authenticated;

-- ---------- admin_report_action: extended, audited ----------
create or replace function public.admin_report_action(
  p_report uuid, p_action text, p_note text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare
  v_rep public.reports%rowtype;
  v_bot uuid;
  v_story uuid;
begin
  perform public.admin_assert();
  select * into v_rep from public.reports where id = p_report for update;
  if not found then raise exception 'report_not_found'; end if;

  if p_action = 'dismiss' then
    update public.reports set status = 'dismissed', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action = 'reviewing' then
    update public.reports set status = 'reviewing',
      assigned_admin_id = auth.uid() where id = p_report;
  elsif p_action = 'resolve' then
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action in ('ban_user','scam_user','fake_user','verify_user',
                     'official_user','premium_user','stars_user',
                     'warn_user','restrict_user') then
    if v_rep.target_user_id is null then
      raise exception 'no_target_user';
    end if;
    if exists (select 1 from public.profiles
                where id = v_rep.target_user_id and role = 'owner'
                  and p_action in ('ban_user','scam_user','fake_user',
                                   'warn_user','restrict_user')) then
      raise exception 'owner_protected';
    end if;
    if p_action = 'warn_user' then
      insert into public.user_warnings(user_id, report_id, message,
          created_by)
      values (v_rep.target_user_id, p_report,
              coalesce(p_note, 'تحذير من الإدارة'), auth.uid());
    elsif p_action = 'restrict_user' then
      -- restriction_reason stays null: profiles_sensitive_columns_null
      -- forbids storing it on profiles; reason lives in the audit log.
      update public.profiles set
        restricted_until = now() + interval '7 days',
        restrict_can_send = false, restrict_can_create = false
       where id = v_rep.target_user_id;
    elsif p_action = 'premium_user' then
      update public.profiles set is_premium = true,
        premium_until = greatest(coalesce(premium_until, now()), now())
          + interval '30 days'
       where id = v_rep.target_user_id;
    elsif p_action = 'stars_user' then
      insert into public.stars_balances(user_id, balance)
      values (v_rep.target_user_id, 100)
      on conflict (user_id) do update
        set balance = public.stars_balances.balance + 100,
            updated_at = now();
    else
      update public.profiles set
        is_banned   = case when p_action = 'ban_user'
                           then true else is_banned end,
        is_scam     = case when p_action = 'scam_user'
                           then true else is_scam end,
        is_fake     = case when p_action = 'fake_user'
                           then true else is_fake end,
        is_verified = case when p_action = 'verify_user'
                           then true else is_verified end,
        is_official = case when p_action = 'official_user'
                           then true else is_official end
       where id = v_rep.target_user_id;
    end if;
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action in ('close_chat','scam_chat','fake_chat','verify_chat') then
    if v_rep.target_chat_id is null then
      raise exception 'no_target_chat';
    end if;
    update public.chats set
      is_closed   = case when p_action = 'close_chat'
                         then true else is_closed end,
      is_scam     = case when p_action = 'scam_chat'
                         then true else is_scam end,
      is_fake     = case when p_action = 'fake_chat'
                         then true else is_fake end,
      is_verified = case when p_action = 'verify_chat'
                         then true else is_verified end
     where id = v_rep.target_chat_id;
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action in ('suspend_bot','scam_bot','fake_bot','verify_bot') then
    select id into v_bot from public.bots
     where id::text = v_rep.target_ref
        or lower(username) = lower(coalesce(v_rep.target_ref, ''));
    if v_bot is null then raise exception 'no_target_bot'; end if;
    update public.bots set
      suspended_until = case when p_action = 'suspend_bot'
                             then now() + interval '30 days'
                             else suspended_until end,
      suspension_reason = case when p_action = 'suspend_bot'
                               then coalesce(p_note, 'report action')
                               else suspension_reason end,
      is_scam = case when p_action = 'scam_bot' then true else is_scam end,
      is_fake = case when p_action = 'fake_bot' then true else is_fake end,
      is_verified = case when p_action = 'verify_bot'
                         then true else is_verified end
     where id = v_bot;
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action = 'delete_message' then
    if v_rep.target_message_id is null then
      raise exception 'no_target_message';
    end if;
    update public.messages set deleted_at = now()
     where id = v_rep.target_message_id;
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action = 'delete_story' then
    begin
      v_story := replace(coalesce(v_rep.target_ref, ''), 'story:', '')::uuid;
    exception when others then
      raise exception 'no_target_story';
    end;
    -- Expire instead of hard-deleting the row (recoverable, audited).
    update public.stories set expires_at = now(), is_pinned = false
     where id = v_story;
    if not found then raise exception 'no_target_story'; end if;
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  elsif p_action = 'deactivate_sticker' then
    update public.sticker_packs set is_active = false
     where id::text = v_rep.target_ref or slug = v_rep.target_ref
        or short_name = v_rep.target_ref;
    if not found then raise exception 'no_target_sticker'; end if;
    update public.reports set status = 'actioned', resolution = p_note,
      resolved_at = now(), assigned_admin_id = auth.uid()
     where id = p_report;
  else
    raise exception 'bad_action';
  end if;

  perform public.admin_audit('report_action', 'report', p_report::text,
    jsonb_build_object('action', p_action, 'note', p_note,
                       'target_type', v_rep.target_type,
                       'category', v_rep.category));
  return (select to_jsonb(r) from public.reports r where id = p_report);
end $function$;

revoke all on function public.admin_report_action(uuid, text, text)
  from public, anon;
grant execute on function public.admin_report_action(uuid, text, text)
  to authenticated;
