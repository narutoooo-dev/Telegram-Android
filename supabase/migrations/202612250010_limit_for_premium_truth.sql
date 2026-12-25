-- limit_for(key, user) read the raw is_premium flag only: the owner
-- (Premium on the server) got free limits and an expired Premium
-- kept Premium limits. Use the same truth as everywhere else.
create or replace function public.limit_for(p_key text, p_user uuid)
returns bigint
language sql stable security definer set search_path = public as $$
  select case when public.flash_is_premium(p_user)
              then premium_value else free_value end
    from public.app_limits where key = p_key;
$$;
