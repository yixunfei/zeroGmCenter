package com.gmweb.repo;

import com.gmweb.model.OidcAccountLink;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OidcAccountLinkRepository extends JpaRepository<OidcAccountLink, Long> {
  Optional<OidcAccountLink> findByIdentityHashAndEnabledTrue(String hash);
  List<OidcAccountLink> findByTenantIdOrderByIdDesc(long tenantId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select a from OidcAccountLink a where a.identityHash = :hash")
  Optional<OidcAccountLink> lockIdentity(@Param("hash") String hash);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select a from OidcAccountLink a where a.tenantId = :tenant and a.id = :id")
  Optional<OidcAccountLink> lockTenantLink(@Param("tenant") long tenantId, @Param("id") long id);
}
