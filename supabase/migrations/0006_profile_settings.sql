-- Finance Tracker: per-account settings kept on the profile row, so they come back after
-- signing out and in again (or on another device).
-- settings_updated_at is the device clock (epoch millis) of the last change; newest wins.
-- Safe to re-run.

alter table public.profiles
  add column if not exists allowance_minor     bigint null check (allowance_minor is null or allowance_minor > 0),
  add column if not exists theme_mode          text   null check (theme_mode is null or theme_mode in ('SYSTEM', 'LIGHT', 'DARK')),
  add column if not exists settings_updated_at bigint null;

-- Column-level grant: users may change only these fields on their own row (RLS profiles_update_own).
grant update (display_name, allowance_minor, theme_mode, settings_updated_at) on public.profiles to authenticated;
