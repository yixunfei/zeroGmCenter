-- Only executed by the MySQL image when initializing the dedicated empty volume.
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'gmapp'@'%';
CREATE USER 'gm_identity_def'@'%' ACCOUNT LOCK;
