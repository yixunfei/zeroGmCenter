CREATE DEFINER = 'gm_identity_def'@'%' PROCEDURE gm_identity_assign_first(
    IN p_tenant BIGINT, IN p_user BIGINT, OUT p_result VARCHAR(40))
SQL SECURITY DEFINER
proc: BEGIN
  DECLARE v_found BOOLEAN DEFAULT TRUE;
  DECLARE v_current VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
  DECLARE v_registered VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
  DECLARE v_raw LONGTEXT CHARACTER SET utf8mb4;
  DECLARE v_count INT DEFAULT 0;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = FALSE;
  SET p_result = NULL;
  IF p_tenant IS NULL OR p_tenant <= 0 OR p_user IS NULL OR p_user <= 0 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
  END IF;
  SELECT business_incarnation INTO v_current FROM users
      WHERE tenant_id = p_tenant AND id = p_user FOR UPDATE;
  IF NOT v_found THEN
    SET p_result = 'NOT_FOUND_OR_TENANT_MISMATCH';
    LEAVE proc;
  END IF;
  IF v_current IS NULL THEN
    CALL gm_identity_v4_next(v_raw);
    IF v_raw IS NULL OR CHAR_LENGTH(v_raw) <> 36 OR OCTET_LENGTH(v_raw) <> 36
        OR NOT REGEXP_LIKE(v_raw, '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$', 'c') THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
    END IF;
    UPDATE users SET business_incarnation = v_raw
        WHERE tenant_id = p_tenant AND id = p_user AND business_incarnation IS NULL;
    SET v_count = ROW_COUNT();
    IF v_count = 1 THEN
      SET p_result = 'ASSIGNED';
      LEAVE proc;
    END IF;
    IF v_count <> 0 THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
    END IF;
    SET v_found = TRUE;
    SELECT business_incarnation INTO v_current FROM users
        WHERE tenant_id = p_tenant AND id = p_user FOR UPDATE;
    IF NOT v_found THEN
      SET p_result = 'NOT_FOUND_OR_TENANT_MISMATCH';
      LEAVE proc;
    END IF;
    IF v_current IS NULL THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
    END IF;
  END IF;
  IF CHAR_LENGTH(v_current) <> 36 OR OCTET_LENGTH(v_current) <> 36
      OR NOT REGEXP_LIKE(v_current, '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$', 'c') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
  END IF;
  SET v_found = TRUE;
  SELECT incarnation INTO v_registered FROM business_user_incarnation_registry
      WHERE incarnation = v_current AND tenant_id = p_tenant FOR SHARE;
  IF NOT v_found THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
  END IF;
  SET p_result = 'ALREADY_ASSIGNED';
END
