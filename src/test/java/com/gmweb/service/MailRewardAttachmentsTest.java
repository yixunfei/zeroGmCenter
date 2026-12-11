package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class MailRewardAttachmentsTest {
  private static final String ITEM = "0009007199254740999";
  private static final String STAMP = "a".repeat(64);
  private final ScopeContextService scopes = mock(ScopeContextService.class);
  private final GameItemOptions options = mock(GameItemOptions.class);
  private final AuthorizationService access = mock(AuthorizationService.class);
  private final GameEnvironment environment = new GameEnvironment();
  private final TestingAuthenticationToken actor = new TestingAuthenticationToken("mail-operator", "unused");
  private final MailRewardAttachments rewards = new MailRewardAttachments(scopes, options, access);

  @BeforeEach
  void scope() {
    TenantContext.set(1L);
    TenantContext.setGame(6L);
    TenantContext.setEnvironment(9L);
    environment.setId(9L);
    environment.setGameId(6L);
    SecurityContextHolder.getContext().setAuthentication(actor);
    when(access.hasTenantPermission(actor, "operations:submit")).thenReturn(true);
    when(scopes.requireGame(6L)).thenReturn(new Game());
    when(scopes.requireEnvironment(9L)).thenReturn(environment);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
    TenantContext.clear();
  }

  @Test
  void revalidatesVersionAndPreservesExactStringIdForTheAdapter() {
    when(options.grantOptions(environment, ITEM, actor))
        .thenReturn(List.of(new GameItemOptions.GrantOption(ITEM, "奖励道具", "v4", STAMP)));
    assertThat(rewards.resolve(fields("9", "v4", 3))).isEqualTo(Map.of("itemId", ITEM, "quantity", 3));
    assertThatThrownBy(() -> rewards.resolve(fields("9", "v3", 3)))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("已变更");
  }

  @Test
  void rejectsWrongEnvironmentAndInvalidQuantityWithoutCatalogueReads() {
    assertThatThrownBy(() -> rewards.resolve(fields("10", "v4", 3)))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("其他环境");
    for (Object quantity : List.of(0, -1, 1.5, 1_000_001L, "1"))
      assertThatThrownBy(() -> rewards.resolve(fields("9", "v4", quantity)))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("整数");
    verifyNoInteractions(options);
  }

  @Test
  void requiresTenantOperationPermissionEvenForTheCatalogueRead() {
    when(access.hasTenantPermission(actor, "operations:submit")).thenReturn(false);
    assertThatThrownBy(() -> rewards.options(ITEM, actor)).isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> rewards.resolve(fields("9", "v4", 3))).isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(options);
  }

  private static Map<String, Object> fields(String environment, String revision, Object quantity) {
    return Map.of("environmentId", environment, "itemId", ITEM, "itemRevision", revision,
        "catalogueStamp", STAMP, "quantity", quantity);
  }

}
