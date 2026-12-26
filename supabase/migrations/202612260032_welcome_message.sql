-- Channel/group Welcome Message (original screen): template stored
-- per chat, sent once per joining account.
alter table public.chats add column if not exists welcome_message text;
create table if not exists public.chat_welcome_sent (
  chat_id uuid not null references public.chats(id) on delete cascade,
  user_id uuid not null,
  sent_at timestamptz not null default now(),
  primary key (chat_id, user_id)
);
alter table public.chat_welcome_sent enable row level security;
revoke all on public.chat_welcome_sent from anon, authenticated;

create or replace function public.flash_welcome_set(
  p_chat uuid, p_text text)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $function$
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  if not public.flash_admin_right(p_chat, 'change_info') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.chats
     set welcome_message = nullif(trim(coalesce(p_text,'')), ''),
         updated_at = now()
   where id = p_chat;
  return jsonb_build_object('ok', true,
    'welcome_message', (select welcome_message from public.chats
                         where id = p_chat));
end $function$;
revoke all on function public.flash_welcome_set(uuid,text) from public, anon;
grant execute on function public.flash_welcome_set(uuid,text) to authenticated;

create or replace function public.flash_welcome_get(p_chat uuid)
returns jsonb language plpgsql stable security definer
set search_path to 'public'
as $function$
declare v_text text; v_owner uuid;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  select welcome_message, owner_id into v_text, v_owner
    from public.chats where id = p_chat;
  return jsonb_build_object('welcome_message', v_text,
    'owner_id', v_owner);
end $function$;
revoke all on function public.flash_welcome_get(uuid) from public, anon;
grant execute on function public.flash_welcome_get(uuid) to authenticated;

create or replace function public.flash_welcome_on_join()
returns trigger language plpgsql security definer
set search_path to 'public'
as $function$
declare v_text text; v_owner uuid; v_inserted int;
begin
  if new.role = 'banned' then return new; end if;
  select welcome_message, owner_id into v_text, v_owner
    from public.chats where id = new.chat_id;
  if v_text is null or v_text = '' or v_owner is null
     or v_owner = new.user_id then
    return new;
  end if;
  insert into public.chat_welcome_sent(chat_id, user_id)
  values (new.chat_id, new.user_id)
  on conflict (chat_id, user_id) do nothing;
  get diagnostics v_inserted = row_count;
  if v_inserted > 0 then
    insert into public.messages(chat_id, sender_id, text, kind)
    values (new.chat_id, v_owner, v_text, 'text');
  end if;
  return new;
end $function$;
drop trigger if exists flash_welcome_on_join_trg on public.chat_members;
create trigger flash_welcome_on_join_trg
  after insert on public.chat_members
  for each row execute function public.flash_welcome_on_join();
