-- v33: News feed fix (renumbered from staged v32 in final integration; SQL unchanged). (For you / Added / search / filters / like-dislike /
-- hide / settings / read position) + official Flash Team channel seed.
-- Telegram Supabase project iupoiaczrjmuuiqawziy only.
-- Apply AFTER v28-v32 (themes/gifts/self-chat/admin/story-chatlist) and before/with the News build.
-- The old get_news_feed(text,text,integer,timestamptz) signature is
-- replaced by one with defaulted extra parameters, so the previous APK
-- (which sends only p_mode/p_query/p_limit/p_before) keeps working.

-- Interest category a channel belongs to (1=News ... 8=Business, matching
-- the original interest-category list the client already serves).
-- Null = uncategorised; ranking deprioritises, never excludes, on mismatch.
alter table public.chats
  add column if not exists interest_category_id integer;

-- Added tab read position (feed.readFeed / updateReadFeed), per filter.
create table if not exists public.feed_read_positions (
  user_id uuid not null references public.profiles(id) on delete cascade,
  filter_id integer not null default 0,
  max_date timestamptz,
  max_chat_id uuid references public.chats(id) on delete set null,
  max_message_id uuid references public.messages(id) on delete set null,
  updated_at timestamptz not null default now(),
  primary key (user_id, filter_id)
);
alter table public.feed_read_positions enable row level security;
drop policy if exists feed_read_positions_own on public.feed_read_positions;
create policy feed_read_positions_own on public.feed_read_positions
  for all to authenticated
  using (user_id = auth.uid()) with check (user_id = auth.uid());

-- For-you recommendation batches: the original client pages For you by
-- asking again (no cursor), so the server remembers what it already
-- served in this recommendation session. Pull-to-refresh (p_refresh)
-- starts a new session. Search never touches this table.
create table if not exists public.feed_served_posts (
  user_id uuid not null references public.profiles(id) on delete cascade,
  message_id uuid not null references public.messages(id) on delete cascade,
  served_at timestamptz not null default now(),
  primary key (user_id, message_id)
);
alter table public.feed_served_posts enable row level security;
drop policy if exists feed_served_posts_own on public.feed_served_posts;
create policy feed_served_posts_own on public.feed_served_posts
  for all to authenticated
  using (user_id = auth.uid()) with check (user_id = auth.uid());
create index if not exists feed_served_posts_served_idx
  on public.feed_served_posts (user_id, served_at);

drop function if exists public.get_news_feed(text, text, integer, timestamptz);

create or replace function public.get_news_feed(
  p_mode text default 'for_you',
  p_query text default '',
  p_limit integer default 30,
  p_before timestamptz default null,
  p_before_id uuid default null,
  p_refresh boolean default false,
  p_exclude_archive boolean default null,
  p_filter_ids integer[] default null,
  p_add_offset integer default 0)
returns jsonb language plpgsql volatile security definer set search_path = public as $$
declare
  v_me uuid := auth.uid();
  v_query text := btrim(coalesce(p_query, ''));
  v_like text;
  v_feed jsonb := '{}'::jsonb;
  v_exclude_archive boolean;
  v_filter_ids integer[];
  v_categories integer[] := '{}';
  v_before_ts timestamptz;
  v_result jsonb;
begin
  if v_me is null then
    return '[]'::jsonb;
  end if;

  select coalesce(us.feed, '{}'::jsonb) into v_feed
    from public.user_settings us where us.user_id = v_me;
  v_feed := coalesce(v_feed, '{}'::jsonb);

  -- Added sources: explicit request settings win; otherwise the saved
  -- feed settings (user_settings.feed) apply. Empty filter list = every
  -- joined channel (original semantics).
  v_exclude_archive := coalesce(p_exclude_archive,
    (v_feed ->> 'exclude_archive')::boolean, false);
  if p_filter_ids is not null then
    v_filter_ids := p_filter_ids;
  elsif jsonb_typeof(v_feed -> 'filter_ids') = 'array' then
    select coalesce(array_agg(x::integer), '{}') into v_filter_ids
      from jsonb_array_elements_text(v_feed -> 'filter_ids') as x;
  else
    v_filter_ids := '{}';
  end if;
  if jsonb_typeof(v_feed -> 'interest_categories') = 'array' then
    select coalesce(array_agg(x::integer), '{}') into v_categories
      from jsonb_array_elements_text(v_feed -> 'interest_categories') as x;
  end if;

  -- Exact Added cursor: resolve the cursor message's real timestamp so
  -- posts inside the same second are neither skipped nor repeated.
  v_before_ts := coalesce(
    (select m.created_at from public.messages m where m.id = p_before_id),
    p_before);

  -- Escape LIKE wildcards in the search query.
  v_like := '%' || replace(replace(replace(v_query, '\', '\\'),
    '%', '\%'), '_', '\_') || '%';

  if p_mode <> 'added' and v_query = '' then
    if coalesce(p_refresh, false) then
      delete from public.feed_served_posts where user_id = v_me;
    end if;
    delete from public.feed_served_posts
      where user_id = v_me and served_at < now() - interval '7 days';
  end if;

  with candidates as (
    select
      m.id as message_id,
      m.created_at as item_created,
      jsonb_build_object(
        'message', to_jsonb(m),
        'chat', to_jsonb(c) - 'invite_link_token',
        'sender', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                   from public.profiles p where p.id = m.sender_id),
        'member_count', (select count(*) from public.chat_members cm
                         where cm.chat_id = c.id),
        'in_news', coalesce((select cm.in_news from public.chat_members cm
                             where cm.chat_id = c.id and cm.user_id = v_me), false),
        'is_member', exists (select 1 from public.chat_members cm
                             where cm.chat_id = c.id and cm.user_id = v_me),
        'liked', (select r.liked from public.feed_post_reactions r
                  where r.user_id = v_me and r.message_id = m.id)
      ) as item,
      -- Recommendation score (For you only): selected interest category,
      -- channels the user liked posts from, verified/official channels,
      -- channels already joined; recency breaks ties.
      (case when c.interest_category_id is not null
             and c.interest_category_id = any (v_categories) then 4 else 0 end)
      + (case when exists (select 1 from public.feed_post_reactions r
                           join public.messages lm on lm.id = r.message_id
                           where r.user_id = v_me and r.liked
                             and lm.chat_id = c.id) then 3 else 0 end)
      + (case when c.is_verified then 2 else 0 end)
      + (case when exists (select 1 from public.chat_members cm
                           where cm.chat_id = c.id and cm.user_id = v_me)
              then 1 else 0 end) as score
    from public.messages m
    join public.chats c on c.id = m.chat_id
    where c.type = 'channel'
      and not coalesce(c.is_closed, false)
      and not coalesce(c.is_scam, false)
      and not coalesce(c.is_fake, false)
      and m.deleted_at is null
      and (m.scheduled_at is null or m.scheduled_at <= now())
      and coalesce(m.kind, 'text') <> 'service'
      and (
        -- Added: every subscribed broadcast channel (joined into Chats
        -- or added to News only), subject to the sources settings.
        -- Hidden-from-For-you does not remove a subscription from Added.
        (p_mode = 'added' and exists (
           select 1 from public.chat_members cm
           where cm.chat_id = c.id and cm.user_id = v_me
             and (not v_exclude_archive
                  or (not coalesce(cm.is_archived, false)
                      and coalesce(cm.folder_id, 0) <> 1))
             and (coalesce(array_length(v_filter_ids, 1), 0) = 0
                  or cm.in_news
                  or coalesce(cm.folder_id, 0) = any (v_filter_ids))))
        -- For you / search: recommended public channel posts, plus
        -- posts from channels the user already joined (incl. private).
        or (p_mode <> 'added' and (c.is_public or exists (
           select 1 from public.chat_members cm
           where cm.chat_id = c.id and cm.user_id = v_me))))
      -- Hidden channels leave For you and its search (original wording).
      and (p_mode = 'added' or not exists (
        select 1 from public.feed_hidden_channels h
        where h.user_id = v_me and h.chat_id = c.id))
      -- Disliked posts leave For you (search still finds them).
      and (p_mode = 'added' or v_query <> '' or not exists (
        select 1 from public.feed_post_reactions r
        where r.user_id = v_me and r.message_id = m.id and not r.liked))
      -- Already-served posts are not repeated inside one For-you session.
      and (p_mode = 'added' or v_query <> '' or not exists (
        select 1 from public.feed_served_posts s
        where s.user_id = v_me and s.message_id = m.id))
      and (v_query = ''
           or m.text ilike v_like escape '\'
           or c.title ilike v_like escape '\'
           or coalesce(c.username, '') ilike v_like escape '\')
      and (p_mode <> 'added' or v_before_ts is null
           or (p_before_id is not null
               and (m.created_at, m.id) < (v_before_ts, p_before_id))
           or (p_before_id is null and m.created_at < v_before_ts))
  ), page as (
    select * from candidates
    order by
      case when p_mode = 'added' then 0 else score end desc,
      item_created desc, message_id desc
    limit greatest(1, least(coalesce(p_limit, 30), 100))
    offset greatest(0, coalesce(p_add_offset, 0))
  )
  select coalesce(jsonb_agg(item order by
           case when p_mode = 'added' then 0 else score end desc,
           item_created desc, message_id desc), '[]'::jsonb)
    into v_result
    from page;

  if p_mode <> 'added' and v_query = '' then
    insert into public.feed_served_posts (user_id, message_id)
    select v_me, (elem -> 'message' ->> 'id')::uuid
      from jsonb_array_elements(v_result) as elem
    on conflict (user_id, message_id) do update set served_at = now();
  end if;

  return v_result;
end $$;
revoke all on function public.get_news_feed(
  text, text, integer, timestamptz, uuid, boolean, boolean, integer[], integer)
  from public, anon;
grant execute on function public.get_news_feed(
  text, text, integer, timestamptz, uuid, boolean, boolean, integer[], integer)
  to authenticated;

-- channels.editChannelNews backing RPC, hardened: broadcast channels
-- only; joining through News requires a public channel (or existing
-- membership / owner-admin); the owner cannot leave via this path.
create or replace function public.set_channel_news(
  p_chat uuid, p_in_news boolean, p_leave boolean default false)
returns boolean language plpgsql security definer set search_path = public as $$
declare
  v_chat public.chats;
  v_member boolean;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  select * into v_chat from public.chats where id = p_chat;
  if not found or v_chat.type <> 'channel' then
    raise exception 'channel_invalid';
  end if;
  if p_leave then
    if v_chat.owner_id = auth.uid() then raise exception 'owner_cannot_leave'; end if;
    delete from public.chat_members
      where chat_id = p_chat and user_id = auth.uid();
    return true;
  end if;
  v_member := exists (select 1 from public.chat_members
                      where chat_id = p_chat and user_id = auth.uid());
  if not v_member and not coalesce(v_chat.is_public, false)
     and not public.is_owner_or_admin() then
    raise exception 'channel_private';
  end if;
  insert into public.chat_members (chat_id, user_id, role, in_news)
  values (p_chat, auth.uid(), 'subscriber', coalesce(p_in_news, false))
  on conflict (chat_id, user_id) do update set in_news = excluded.in_news;
  return true;
end $$;
revoke all on function public.set_channel_news(uuid, boolean, boolean)
  from public, anon;
grant execute on function public.set_channel_news(uuid, boolean, boolean)
  to authenticated;

-- Official Flash Team channel seed.
-- Authorisation on record: the owner account is the official account
-- (profiles.role='owner', is_official) and official announcements are
-- in the approved Admin scope; 'flashteam' was reserved for this in v2.
-- Idempotent: re-running never duplicates the channel or the welcome
-- posts, and never overwrites an existing channel's title/posts.
-- If no owner profile exists yet, the seed is skipped (no invented
-- owner) and can be re-run by re-applying this block after claiming.
do $$
declare
  v_owner uuid;
  v_channel uuid;
  v_created boolean := false;
begin
  select id into v_owner from public.profiles
    where role = 'owner' order by created_at limit 1;
  if v_owner is null then
    raise notice 'news seed skipped: no owner profile yet';
    return;
  end if;

  select id into v_channel from public.chats
    where username = 'flashteam' and type = 'channel' limit 1;
  if v_channel is null then
    insert into public.chats
      (type, title, username, description, is_public, is_verified,
       owner_id, interest_category_id)
    values
      ('channel', 'Flash Team', 'flashteam',
       'Official Flash Team announcements.', true, true, v_owner, 1)
    returning id into v_channel;
    v_created := true;
  end if;

  insert into public.chat_members (chat_id, user_id, role, in_news)
  values (v_channel, v_owner, 'owner', false)
  on conflict (chat_id, user_id) do nothing;

  update public.premium_usernames
     set status = 'owned', owner_chat_id = v_channel, owner_id = null,
         updated_at = now()
   where username = 'flashteam';

  -- Welcome posts only with a freshly created channel: if the owner
  -- later deletes them, re-applying this migration must not resurrect
  -- public content he removed.
  if v_created then
    insert into public.messages (chat_id, sender_id, text, kind)
    values
      (v_channel, v_owner,
       'Welcome to Flash Team — this is our official channel. '
       || 'أهلًا بكم في القناة الرسمية لفريق فلاش.', 'text'),
      (v_channel, v_owner,
       'Official announcements and updates will be published here. '
       || 'ستُنشر هنا الإعلانات والتحديثات الرسمية.', 'text');
    update public.chats set last_message_at = now() where id = v_channel;
  end if;
end $$;
