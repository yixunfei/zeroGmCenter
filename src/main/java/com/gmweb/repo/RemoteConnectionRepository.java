package com.gmweb.repo; import com.gmweb.model.*; import org.springframework.data.jpa.repository.JpaRepository; import java.util.*; public interface RemoteConnectionRepository extends JpaRepository<RemoteConnection,Long>{ long countBySecretReferenceId(Long secretReferenceId); List<RemoteConnection> findByTenantId(Long tenantId); Optional<RemoteConnection> findByTenantIdAndId(Long tenantId,Long id);
  List<RemoteConnection> findByTenantIdOrderByIdAsc(Long tenantId);
  Optional<RemoteConnection> findByTenantIdAndName(Long tenantId,String name);
}
