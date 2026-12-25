-- Fix from two-account simulation of 202612250007: messages.media is
-- NOT NULL default '{}', and the auto-reply insert passed SQL NULL
-- for text-only templates, which would have failed the sender's
-- message insert too. Coalesce to '{}'.
do $$
declare v_def text;
begin
  select pg_get_functiondef(p.oid) into v_def
    from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'business_auto_reply';
  v_def := replace(v_def, 'v_msg -> ''media'',',
                   'coalesce(v_msg -> ''media'', ''{}''::jsonb),');
  execute v_def;
end $$;
