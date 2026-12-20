-- Shared folders: in the model only. Their share list and any shared-root rule come with the shared-folders work.

alter table folders drop constraint folders_visibility_check;
alter table folders add constraint folders_visibility_check check (visibility in ('public', 'private', 'shared'));
