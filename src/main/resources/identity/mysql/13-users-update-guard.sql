CREATE DEFINER = 'gm_identity_def'@'%' TRIGGER gm_identity_users_update
BEFORE UPDATE ON users FOR EACH ROW
BEGIN
  IF NOT (OLD.id <=> NEW.id) OR NOT (OLD.tenant_id <=> NEW.tenant_id) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
  END IF;
  IF NOT (OLD.business_incarnation <=> NEW.business_incarnation) THEN
    IF OLD.business_incarnation IS NOT NULL OR NEW.business_incarnation IS NULL THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
    END IF;
    INSERT INTO business_user_incarnation_registry(incarnation, tenant_id)
        VALUES (NEW.business_incarnation, NEW.tenant_id);
  END IF;
END
