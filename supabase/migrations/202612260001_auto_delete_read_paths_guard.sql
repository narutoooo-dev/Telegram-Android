-- Auto-delete read-path guard (2026-12-26)
-- Migration 202612250019 hid expired rows via RLS and wrapped
-- get_dialogs_full / flash_chat_history / flash_history_page /
-- flash_chat_media_counts with a purge-first wrapper. Three
-- SECURITY DEFINER read paths were not wrapped and could surface
-- an expired row in the window before the per-minute cron purge:
--   flash_replies  (thread replies / channel comments)
--   get_news_feed  (news feed message previews)
--   get_chat_list  (legacy chat-list preview)
-- Same purge-first wrapper pattern; signatures, defaults, return
-- types and grants are preserved. can_read_message additionally
-- stops vouching for an expired row.
-- WARNING (same as 019): a later migration redefining any of
-- these functions directly must re-apply this wrapper.

do $$
declare
  v_spec text[];
  v_specs text[][] := array[
    array['flash_replies',
          'p_chat uuid, p_root_seq bigint, p_offset_id bigint, '
          || 'p_add_offset integer, p_limit integer',
          'p_chat, p_root_seq, p_offset_id, p_add_offset, p_limit',
          'jsonb'],
    array['get_news_feed',
          'p_mode text default ''for_you'', p_query text default '''', '
          || 'p_limit integer default 30, '
          || 'p_before timestamptz default null, '
          || 'p_before_id uuid default null, '
          || 'p_refresh boolean default false, '
          || 'p_exclude_archive boolean default null, '
          || 'p_filter_ids integer[] default null, '
          || 'p_add_offset integer default 0',
          'p_mode, p_query, p_limit, p_before, p_before_id, '
          || 'p_refresh, p_exclude_archive, p_filter_ids, p_add_offset',
          'jsonb'],
    array['get_chat_list', '', '',
          'table(chat_id uuid, type text, title text, username text, '
          || 'avatar_url text, is_public boolean, is_verified boolean, '
          || 'last_message_at timestamptz, last_message_text text, '
          || 'last_message_kind text, last_sender_id uuid, '
          || 'unread_count bigint, is_pinned boolean, '
          || 'is_archived boolean, is_muted boolean)']
  ];
begin
  foreach v_spec slice 1 in array v_specs loop
    if to_regprocedure('public.' || v_spec[1] || '_ad_impl('
        || case v_spec[1]
             when 'flash_replies' then 'uuid,bigint,bigint,integer,integer'
             when 'get_news_feed' then
               'text,text,integer,timestamptz,uuid,boolean,boolean,integer[],integer'
             else '' end || ')') is null then
      execute format('alter function public.%I(%s) rename to %I',
        v_spec[1],
        case v_spec[1]
          when 'flash_replies' then 'uuid,bigint,bigint,integer,integer'
          when 'get_news_feed' then
            'text,text,integer,timestamptz,uuid,boolean,boolean,integer[],integer'
          else '' end,
        v_spec[1] || '_ad_impl');
    end if;
    execute format('drop function if exists public.%I(%s)',
      v_spec[1],
      case v_spec[1]
        when 'flash_replies' then 'uuid,bigint,bigint,integer,integer'
        when 'get_news_feed' then
          'text,text,integer,timestamptz,uuid,boolean,boolean,integer[],integer'
        else '' end);
    if v_spec[1] = 'get_chat_list' then
      execute format(
        'create function public.%I() returns %s '
        || 'language plpgsql security definer '
        || 'set search_path to ''public'' as $w$ '
        || 'begin '
        || 'perform public.flash_purge_expired_messages(null, 500); '
        || 'return query select * from public.%I(); '
        || 'end $w$', v_spec[1], v_spec[4], v_spec[1] || '_ad_impl');
    else
      execute format(
        'create function public.%I(%s) returns %s '
        || 'language plpgsql security definer '
        || 'set search_path to ''public'' as $w$ '
        || 'begin '
        || 'perform public.flash_purge_expired_messages(null, 500); '
        || 'return public.%I(%s); '
        || 'end $w$',
        v_spec[1], v_spec[2], v_spec[4],
        v_spec[1] || '_ad_impl', v_spec[3]);
    end if;
    execute format(
      'revoke all on function public.%I(%s) from public, anon',
      v_spec[1] || '_ad_impl',
      case v_spec[1]
        when 'flash_replies' then 'uuid,bigint,bigint,integer,integer'
        when 'get_news_feed' then
          'text,text,integer,timestamptz,uuid,boolean,boolean,integer[],integer'
        else '' end);
    execute format(
      'revoke all on function public.%I(%s) from public, anon',
      v_spec[1],
      case v_spec[1]
        when 'flash_replies' then 'uuid,bigint,bigint,integer,integer'
        when 'get_news_feed' then
          'text,text,integer,timestamptz,uuid,boolean,boolean,integer[],integer'
        else '' end);
    execute format(
      'grant execute on function public.%I(%s) to authenticated',
      v_spec[1],
      case v_spec[1]
        when 'flash_replies' then 'uuid,bigint,bigint,integer,integer'
        when 'get_news_feed' then
          'text,text,integer,timestamptz,uuid,boolean,boolean,integer[],integer'
        else '' end);
  end loop;
end $$;

create or replace function public.can_read_message(p_message uuid)
returns boolean language sql stable security definer
set search_path to 'public' as $$
  select exists (select 1 from public.messages m
                 where m.id = p_message
                   and (m.expire_at is null or m.expire_at > now())
                   and public.can_read_chat(m.chat_id));
$$;
