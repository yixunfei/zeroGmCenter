CREATE DEFINER = 'gm_identity_def'@'%' PROCEDURE gm_identity_v4_next(OUT p_raw LONGTEXT CHARACTER SET utf8mb4)
SQL SECURITY DEFINER
BEGIN
  DECLARE v_hex CHAR(32) CHARACTER SET ascii;
  SET v_hex = LOWER(HEX(RANDOM_BYTES(16)));
  SET p_raw = CONCAT(SUBSTRING(v_hex, 1, 8), '-', SUBSTRING(v_hex, 9, 4), '-4',
      SUBSTRING(v_hex, 14, 3), '-',
      SUBSTRING('89ab', 1 + (CONV(SUBSTRING(v_hex, 17, 1), 16, 10) & 3), 1),
      SUBSTRING(v_hex, 18, 3), '-', SUBSTRING(v_hex, 21, 12));
END
