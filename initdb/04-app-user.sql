-- The official MySQL entrypoint creates MYSQL_USER with MYSQL_PASSWORD and
-- grants access to MYSQL_DATABASE before executing initdb scripts.
-- Connector/J 8.0.33 supports caching_sha2_password; no fixed SQL password or
-- deprecated mysql_native_password plugin is needed for a new installation.
SELECT 'Application account is managed by MYSQL_USER / MYSQL_PASSWORD' AS account_setup;
