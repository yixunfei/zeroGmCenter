package com.gmweb.repo;
import com.gmweb.model.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;
public interface UserRepository extends JpaRepository<User,Long>{
  Optional<User> findByUsername(String username);
  Optional<User> findByUsernameAndTenantId(String username, Long tenantId);
  Optional<User> findByTenantIdAndId(Long tenantId, Long id);
  Page<User> findByTenantId(Long tenantId, Pageable pageable);
  Page<User> findByTenantIdAndUsernameContainingIgnoreCase(Long tenantId, String username, Pageable pageable);
  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @org.springframework.data.jpa.repository.Query("select u from User u where u.username = :username")
  Optional<User> findForAuthentication(@org.springframework.data.repository.query.Param("username") String username);
}
