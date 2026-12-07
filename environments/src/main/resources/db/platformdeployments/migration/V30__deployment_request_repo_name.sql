-- THE REPOSITORY NAME A RELEASE CAME FROM (qits-3259).
--
-- pd_deployment_request already records repo_id (the git host's storage key) and project_id. This
-- adds the repository's name, as the release stated it, so the deployer can bind an application to
-- the repository that releases it: a later release of the same application from ANOTHER
-- repository is refused (ApplicationBindings). NULL on every row written before this column, and
-- on a release that stated no name; such a row binds by repo_id alone.
alter table pd_deployment_request add column repo_name varchar(255);
