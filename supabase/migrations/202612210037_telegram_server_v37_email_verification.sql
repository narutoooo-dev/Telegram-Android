-- v37: account-email link/change/verify/resend + recovery (Settings).
-- Telegram Supabase project iupoiaczrjmuuiqawziy ONLY. NOT applied by the
-- staging agent; apply as a named migration, then deploy the
-- flash-email-verify Edge Function and set its secrets (see README).
--
-- Flow: signed-in user (phone + bot login, unchanged) links/changes the
-- account email in the original Settings screen -> server mails a
-- 6-digit code to that Gmail/address -> user enters it in the original
-- code screen -> only then profiles.recovery_email is stored (persists,
-- shown masked via my_recovery_email_pattern) and can later prove
-- ownership for recovery. Resend = send again (cooldown + hourly cap in
-- the Edge Function). Codes are stored ONLY as salted SHA-256 hashes.

alter table public.profiles
  add column if not exists recovery_email_verified_at timestamptz;

create table if not exists public.email_verifications (
  user_id uuid primary key references auth.users(id) on delete cascade,
  email text not null,
  code_hash text not null,
  purpose text not null default '',
  attempts int not null default 0,
  send_count int not null default 1,
  window_started_at timestamptz not null default now(),
  last_sent_at timestamptz not null default now(),
  expires_at timestamptz not null,
  created_at timestamptz not null default now()
);

-- Deny-all for clients: only the Edge Function (service role) touches
-- codes. No anon/authenticated policy is created on purpose.
alter table public.email_verifications enable row level security;
revoke all on public.email_verifications from anon, authenticated;

-- Masked pattern for the original Settings screen (login_email_pattern).
-- Returns e.g. 'na***@gmail.com' for the CALLER only; never the address.
create or replace function public.my_recovery_email_pattern()
returns text
language sql
security definer
set search_path = public
as $$
  select case
    when p.recovery_email is null or p.recovery_email = '' then ''
    when position('@' in p.recovery_email) < 3 then '***@' ||
      split_part(p.recovery_email, '@', 2)
    else left(split_part(p.recovery_email, '@', 1), 2) || '***@' ||
      split_part(p.recovery_email, '@', 2)
  end
  from public.profiles p
  where p.id = auth.uid();
$$;

revoke all on function public.my_recovery_email_pattern() from public, anon;
grant execute on function public.my_recovery_email_pattern() to authenticated;

-- Housekeeping helper (call from a scheduled job if desired; harmless
-- if never called because expiry is checked on every verify).
create or replace function public.purge_expired_email_verifications()
returns void
language sql
security definer
set search_path = public
as $$
  delete from public.email_verifications where expires_at < now();
$$;
revoke all on function public.purge_expired_email_verifications()
  from public, anon, authenticated;
