-- WHEN A REFUSED RELEASE WAS ANNOUNCED (qits-3256).
--
-- A release refused before it had a deployment row (the first release of an application whose
-- deployments.yml is refused) is recorded as a request row with an UNMET gate and no deployment.
-- Its DeploymentFailed is announced once; this column says it was, so a second intake of the same
-- release (a rerun announces SoftwareRelease again) neither writes a second row nor announces
-- again. NULL on every other row, and on a refused row whose announcement has not gone out yet.
alter table pd_deployment_request add column refusal_announced_at timestamp(6) with time zone;
