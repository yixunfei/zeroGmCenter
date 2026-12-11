package com.gmweb.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

class GameItemOptionsTest {
  private final DynamicApiExecutionService modules = mock(DynamicApiExecutionService.class);
  private final ScopeContextService scopes = mock(ScopeContextService.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final Authentication actor = mock(Authentication.class);
  private final GameItemOptions options = new GameItemOptions(modules, scopes, authorization);
  private static final Map<String, Object> REQUEST = Map.of("gameId", "5", "environmentId", "7", "q", "potion");

  @BeforeEach
  void scope() {
    TenantContext.set(1L);
    TenantContext.setGame(5L);
    TenantContext.setEnvironment(7L);
    var environment = new GameEnvironment();
    environment.setGameId(5L);
    environment.setEnabled(true);
    environment.setStatus("ACTIVE");
    var game = new Game();
    game.setEnabled(true);
    when(scopes.requireEnvironment(7)).thenReturn(environment);
    when(scopes.requireGame(5)).thenReturn(game);
    when(authorization.hasResourcePermission(actor, "module:execute", 5L, 7L, null)).thenReturn(true);
  }

  @AfterEach
  void reset() {
    TenantContext.clear();
  }

  @Test
  void projectsOnlyItemIdAndNameForTheCurrentEnvironment() {
    when(modules.readItemCatalogue("item-catalogue", REQUEST)).thenReturn(Mono.just(Map.of(
        "gameId", 5, "environmentId", "7",
        "items", List.of(Map.of("itemId", "9007199254740997", "name", "Potion", "cost", 1234)))));
    assertThat(options.search("item-catalogue", " potion ", actor).block())
        .containsExactly(new GameItemOptions.Option("9007199254740997", "Potion"));
  }

  @Test
  void refusesAnUnrelatedScopeBeforeReadingAndRejectsAWrongScopeReply() {
    when(authorization.hasResourcePermission(actor, "module:execute", 5L, 7L, null)).thenReturn(false);
    assertThatThrownBy(() -> options.search("item-catalogue", "potion", actor)).isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(modules);
    when(authorization.hasResourcePermission(actor, "module:execute", 5L, 7L, null)).thenReturn(true);
    when(modules.readItemCatalogue("item-catalogue", REQUEST)).thenReturn(Mono.just(Map.of(
        "gameId", 5, "environmentId", 8, "items", List.of())));
    assertThatThrownBy(() -> options.search("item-catalogue", "potion", actor).block())
        .isInstanceOf(OperationConflictException.class);
  }
}
