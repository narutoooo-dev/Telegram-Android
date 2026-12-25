-- Premium server guards: features the original client gates behind
-- Premium must also be refused by the server for a free account
-- calling the API directly. Clearing a Premium setting is always
-- allowed so expiry never traps a config.
create or replace function public.flash_guard_premium_profile()
returns trigger
language plpgsql security definer set search_path = public as $$
begin
  if auth.uid() is null or public.is_owner_or_admin()
     or public.flash_is_premium(new.id) then
    return new;
  end if;
  if tg_op = 'UPDATE' then
    if new.emoji_status_document_id is not null
       and new.emoji_status_document_id
             is distinct from old.emoji_status_document_id then
      raise exception 'PREMIUM_REQUIRED';
    end if;
    if new.color_index is distinct from old.color_index
       and coalesce(new.color_index, 0) <> 0 then
      raise exception 'PREMIUM_REQUIRED';
    end if;
    if new.profile_color_index is distinct from old.profile_color_index
       and coalesce(new.profile_color_index, 0) <> 0 then
      raise exception 'PREMIUM_REQUIRED';
    end if;
    if coalesce(new.business, '{}'::jsonb)
         is distinct from coalesce(old.business, '{}'::jsonb)
       and coalesce(new.business, '{}'::jsonb) <> '{}'::jsonb
       and not (coalesce(old.business, '{}'::jsonb)
                  @> coalesce(new.business, '{}'::jsonb)) then
      raise exception 'PREMIUM_REQUIRED';
    end if;
  else
    if new.emoji_status_document_id is not null then
      new.emoji_status_document_id := null;
    end if;
    if coalesce(new.business, '{}'::jsonb) <> '{}'::jsonb then
      new.business := '{}'::jsonb;
    end if;
  end if;
  return new;
end $$;
drop trigger if exists flash_guard_premium_profile_trigger
  on public.profiles;
create trigger flash_guard_premium_profile_trigger
  before insert or update on public.profiles
  for each row execute function public.flash_guard_premium_profile();

-- Story caption length by tier (app_limits story_caption_chars).
create or replace function public.flash_guard_story_caption()
returns trigger
language plpgsql security definer set search_path = public as $$
begin
  if new.caption is not null and char_length(new.caption) >
     coalesce(public.limit_for('story_caption_chars', new.author_id), 200)
  then
    raise exception 'story_caption_too_long';
  end if;
  return new;
end $$;
drop trigger if exists flash_guard_story_caption_trigger
  on public.stories;
create trigger flash_guard_story_caption_trigger
  before insert or update of caption on public.stories
  for each row execute function public.flash_guard_story_caption();

-- Folder count by tier (app_limits folders), own inserts only.
create or replace function public.flash_guard_folder_limit()
returns trigger
language plpgsql security definer set search_path = public as $$
declare v_limit bigint;
begin
  if auth.uid() is not null and auth.uid() = new.owner_id
     and not public.is_owner_or_admin() then
    v_limit := public.limit_for('folders', new.owner_id);
    if v_limit is not null and (select count(*) from public.chat_folders
                                 where owner_id = new.owner_id) >= v_limit
    then
      raise exception 'folders_limit_reached';
    end if;
  end if;
  return new;
end $$;
drop trigger if exists flash_guard_folder_limit_trigger
  on public.chat_folders;
create trigger flash_guard_folder_limit_trigger
  before insert on public.chat_folders
  for each row execute function public.flash_guard_folder_limit();
