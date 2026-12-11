package com.gmweb.web;

import com.gmweb.service.GameItemOptions;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api/game-items/options")
public class GameItemOptionsController {
  private final GameItemOptions items;

  public GameItemOptionsController(GameItemOptions items) {
    this.items = items;
  }

  @GetMapping
  public Mono<ApiResponse<List<GameItemOptions.Option>>> search(@RequestParam String module,
      @RequestParam(defaultValue = "") String search, Authentication actor) {
    return items.search(module, search, actor).map(ApiResponse::ok);
  }
}
