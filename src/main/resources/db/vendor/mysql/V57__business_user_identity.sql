CREATE TABLE business_user_incarnation_registry (
    incarnation VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    CONSTRAINT uq_identity_registry_tenant UNIQUE (incarnation, tenant_id),
    CONSTRAINT ck_identity_registry_v4 CHECK (
        CHAR_LENGTH(incarnation) = 36 AND OCTET_LENGTH(incarnation) = 36
        AND REGEXP_LIKE(incarnation, '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$', 'c')
    )
) ENGINE=InnoDB;

ALTER TABLE users
    ADD business_incarnation VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT uq_identity_user_incarnation UNIQUE (business_incarnation),
    ADD CONSTRAINT ck_identity_user_v4 CHECK (
        business_incarnation IS NULL OR (
            CHAR_LENGTH(business_incarnation) = 36 AND OCTET_LENGTH(business_incarnation) = 36
            AND REGEXP_LIKE(business_incarnation, '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$', 'c')
        )
    ),
    ADD CONSTRAINT fk_identity_user_registry FOREIGN KEY (business_incarnation, tenant_id)
        REFERENCES business_user_incarnation_registry (incarnation, tenant_id);

DELIMITER $$

CREATE DEFINER = 'gm_identity_def'@'%' PROCEDURE gm_identity_v4_next(OUT p_raw LONGTEXT CHARACTER SET utf8mb4)
SQL SECURITY DEFINER
BEGIN
  DECLARE v_hex CHAR(32) CHARACTER SET ascii;
  SET v_hex = LOWER(HEX(RANDOM_BYTES(16)));
  SET p_raw = CONCAT(SUBSTRING(v_hex, 1, 8), '-', SUBSTRING(v_hex, 9, 4), '-4',
      SUBSTRING(v_hex, 14, 3), '-',
      SUBSTRING('89ab', 1 + (CONV(SUBSTRING(v_hex, 17, 1), 16, 10) & 3), 1),
      SUBSTRING(v_hex, 18, 3), '-', SUBSTRING(v_hex, 21, 12));
END$$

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
END$$

CREATE DEFINER = 'gm_identity_def'@'%' TRIGGER gm_identity_users_insert
BEFORE INSERT ON users FOR EACH ROW
BEGIN
  IF NEW.business_incarnation IS NOT NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Identity storage operation failed';
  END IF;
END$$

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
END$$

DELIMITER ;
