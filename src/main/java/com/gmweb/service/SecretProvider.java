package com.gmweb.service;

import com.gmweb.model.RemoteConnection;
import com.gmweb.model.SecretReference;
import com.gmweb.security.TenantContext;
import com.gmweb.repo.SecretReferenceRepository;
import com.gmweb.platform.EnvSecretResolver;
import com.gmweb.platform.SecretResolver;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves a secret at execution time through the configured provider (roadmap OPS-001).
 *
 * <p>Secret values never come from an API payload. Providers are looked up by name so
 * ENV, Vault and future cloud secret managers are interchangeable per reference.
 */
@Service
public class SecretProvider {
  private final SecretReferenceRepository repository;
  private final Map<String, SecretResolver> resolvers = new HashMap<>();

  public SecretProvider(SecretReferenceRepository repository, List<SecretResolver> providers,
      EnvSecretResolver environmentResolver) {
    this.repository = repository;
    for (SecretResolver resolver : providers) resolvers.put(resolver.provider().toUpperCase(Locale.ROOT), resolver);
    resolvers.putIfAbsent("ENV", environmentResolver);
  }

  public String resolve(RemoteConnection connection) {
    if (connection == null || connection.getSecretReferenceId() == null) return null;
    return resolve(connection.getSecretReferenceId());
  }

  public String resolve(Long id) {
    return resolve(TenantContext.require(), id);
  }

  /**
   * Resolves a secret for an explicit tenant. Used by workers that act on behalf of a
   * tenant outside a request thread.
   */
  public String resolve(long tenantId, Long id) {
    return resolveConfigured(configured(tenantId, id));
  }

  SecretReference configured(long tenantId, Long id) {
    SecretReference secret = repository.findByTenantIdAndId(tenantId, id)
        .orElseThrow(() -> new IllegalArgumentException("Configured secret was not found"));
    if (!secret.isEnabled()) throw new IllegalArgumentException("Configured secret is unavailable");
    return secret;
  }

  String resolveConfigured(SecretReference secret) {
    String provider = secret.getProvider() == null ? "ENV" : secret.getProvider().trim().toUpperCase(Locale.ROOT);
    // Pre-V6 rows kept a plaintext value; it is readable once and never accepted for new writes.
    if ("ENV".equals(provider) && (secret.getReference() == null || secret.getReference().isBlank())) {
      if (secret.getSecretKey() != null && !secret.getSecretKey().isBlank()) return secret.getSecretKey();
      throw new IllegalArgumentException("Configured secret is unavailable");
    }
    SecretResolver resolver = resolvers.get(provider);
    if (resolver == null) throw new IllegalArgumentException("Configured secret provider is not supported");
    return resolver.resolve(secret.getReference());
  }
}
