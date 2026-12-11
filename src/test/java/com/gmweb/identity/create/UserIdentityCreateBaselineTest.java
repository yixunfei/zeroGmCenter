package com.gmweb.identity.create;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.gmweb.security.TenantContext;
import com.gmweb.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:create_baseline;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "app.scheduler.enabled=false", "app.scheduler.recovery.enabled=false",
    "app.data-platform.worker.enabled=false"
})
class UserIdentityCreateBaselineTest {
  @Autowired UserService users;
  @Autowired JdbcTemplate jdbc;

  @Test void newUserMustHaveIdentity() {
    TenantContext.set(1L);
    try {
      var created = users.create("test", "create-baseline", "Strong123!", "viewer");
      assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM business_user_identity WHERE user_id=?",
          Integer.class, created.getId()));
    } finally {
      TenantContext.clear();
    }
  }
}
