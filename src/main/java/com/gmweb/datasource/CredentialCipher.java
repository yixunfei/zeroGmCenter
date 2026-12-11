package com.gmweb.datasource;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class CredentialCipher {
  private final String key;
  private final SecureRandom random = new SecureRandom();
  public CredentialCipher(@Value("${app.data-platform.encryption-key:}") String key) { this.key = key; }

  public String encrypt(String password, long tenant) {
    if (password == null || password.isEmpty()) return null;
    byte[] nonce = new byte[12];
    random.nextBytes(nonce);
    try {
      Cipher cipher = cipher(Cipher.ENCRYPT_MODE, nonce, tenant);
      return Base64.getEncoder().encodeToString(nonce) + "."
          + Base64.getEncoder().encodeToString(cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException("无法加密连接凭据");
    }
  }
  public String decrypt(String encrypted, long tenant) {
    if (encrypted == null || encrypted.isBlank()) return "";
    try {
      String[] parts = encrypted.split("\\.", -1);
      if (parts.length != 2) throw new IllegalArgumentException();
      Cipher cipher = cipher(Cipher.DECRYPT_MODE, Base64.getDecoder().decode(parts[0]), tenant);
      return new String(cipher.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new IllegalStateException("连接凭据无法解密，请检查主密钥或重新设置密码");
    }
  }
  private Cipher cipher(int mode, byte[] nonce, long tenant) throws java.security.GeneralSecurityException {
    byte[] bytes;
    try { bytes = Base64.getDecoder().decode(key); }
    catch (IllegalArgumentException e) { throw new IllegalStateException("连接主密钥必须为 Base64 编码的 32 字节密钥"); }
    if (bytes.length != 32) throw new IllegalStateException("请先配置 APP_DATA_PLATFORM_ENCRYPTION_KEY（32 字节随机密钥的 Base64）");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, new SecretKeySpec(bytes, "AES"), new GCMParameterSpec(128, nonce));
    cipher.updateAAD(("gmweb-connection:" + tenant).getBytes(StandardCharsets.UTF_8));
    return cipher;
  }
}
