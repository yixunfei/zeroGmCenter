CREATE DEFINER = 'gm_identity_def'@'%' TRIGGER gm_identity_users_insert
BEFORE INSERT ON users FOR EACH ROW
BEGIN
  IF NEW.business_incarnation IS NOT NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
  END IF;
END
