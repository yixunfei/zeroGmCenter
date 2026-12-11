package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.gmweb.identity.store.BusinessUserIdentityReader;
import com.gmweb.model.User;
import com.gmweb.repo.*;
import com.gmweb.security.AuthorizationService;
import jakarta.persistence.EntityManager;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Optional;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

class IdentityReadBoundaryTest {
  @Test void strictTokenAndNoTransactionFailClosedWithoutCause() {
    String valid = "f1111111-1111-4111-8111-111111111111";
    assertTrue(BusinessUserIdentityReader.valid(valid));
    for (String input : List.of(valid.toUpperCase(), valid + " ", " " + valid,
        valid.replace("-4111-", "-5111-"), valid.replace("-8111-", "-7111-"), valid.replace('f', 'ｆ'))) {
      assertFalse(BusinessUserIdentityReader.valid(input));
    }
    var identity = new BusinessUserIdentityReader(mock(EntityManager.class), mock(javax.sql.DataSource.class));
    var error = assertThrows(IllegalStateException.class,
        () -> identity.readEligible(BusinessUserIdentityReader.Dialect.H2, 1, 1));
    assertEquals("Identity read failed", error.getMessage());
    assertNull(error.getCause());
    for (var constructor : LegacyApprovalRecipientReader.AuthorizedReference.class.getDeclaredConstructors())
      assertTrue(Modifier.isPrivate(constructor.getModifiers()));
    for (var method : LegacyApprovalRecipientReader.RoutePreparation.class.getDeclaredMethods())
      if (method.getName().equals("captured")) assertTrue(Modifier.isPrivate(method.getModifiers()));
  }

  @Test void usernameLookupMustMatchThePreviouslyLoadedUserId() {
    var users = mock(UserRepository.class);
    var service = new AuthorizationService(users, mock(TenantMemberRepository.class),
        mock(MemberRoleAssignmentRepository.class), mock(RoleRepository.class), mock(RolePermissionRepository.class),
        mock(PermissionRepository.class), mock(ResourceScopeRepository.class));
    var user = new User(); user.setId(902L); user.setTenantId(1L); user.setUsername("candidate");
    when(users.findByUsernameAndTenantId("candidate", 1L)).thenReturn(Optional.of(user));
    var auth = new UsernamePasswordAuthenticationToken("candidate", null, List.of()); auth.setDetails(1L);
    var error = assertThrows(IllegalStateException.class, () -> service.hasForRecipient(auth, "config:read", 1, 901));
    assertEquals("Recipient authorization failed", error.getMessage());
    assertNull(error.getCause());
  }

  @Test void disabledAndLockedUsersSkipIdentityAndProxyExitFailureDiscardsEligibleResult() throws Exception {
    try (var f = new IdentityReadFixture(false)) {
      f.seed(905, 1); f.configure(905);
      f.execute("UPDATE users SET enabled=FALSE WHERE id=905");
      int before = f.identityReads.get();
      assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
      assertEquals(before, f.identityReads.get());
      f.execute("UPDATE users SET enabled=TRUE, locked_until=TIMESTAMP '2099-01-01 00:00:00' WHERE id=905");
      assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
      assertEquals(before, f.identityReads.get());
      f.execute("UPDATE users SET locked_until=NULL, username='   ' WHERE id=905");
      assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
      assertEquals(before, f.identityReads.get());
      f.execute("UPDATE users SET username='read-d01-905' WHERE id=905");
      f.execute("UPDATE tenants SET lifecycle_state='SUSPENDED' WHERE id=1");
      assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
      assertEquals(before, f.identityReads.get());
      f.execute("UPDATE tenants SET lifecycle_state='ACTIVE' WHERE id=1");
      f.assign(1, 905);
      var reader = (Advised) f.context.getBean(LegacyApprovalRecipientReader.class);
      MethodInterceptor failure = invocation -> {
        Object result = invocation.proceed();
        if (invocation.getMethod().getName().equals("prepareRouteH2"))
          throw new IllegalStateException("private proxy cleanup diagnostic");
        return result;
      };
      reader.addAdvice(0, failure);
      try {
        var closed = f.prepare();
        assertEquals(LegacyApprovalRecipients.Status.PREPARE_FAILED, closed.status());
        assertTrue(closed.recipients().references().isEmpty());
        assertTrue(closed.authorizedReferences().isEmpty());
        assertFalse(closed.toString().contains("private"));
      } finally { reader.removeAdvice(failure); }
      assertEquals(LegacyApprovalRecipients.Status.ELIGIBLE, f.prepare().status());
    }
  }
}
