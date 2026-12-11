package com.gmweb.web;

import com.gmweb.service.PageReleaseService;
import com.gmweb.service.PageBoundQueryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/pages")
public class PublishedPageController {
  private final PageReleaseService pages;
  private final PageBoundQueryService queries;

  public PublishedPageController(PageReleaseService pages, PageBoundQueryService queries) {
    this.pages = pages;
    this.queries = queries;
  }

  @GetMapping("/by-route")
  public ApiResponse<?> byRoute(@RequestParam String route) {
    return ApiResponse.ok(pages.published(route));
  }

  @PostMapping("/query")
  @PreAuthorize("@authorizationService.has(authentication, 'query:read')")
  public ApiResponse<?> query(@Valid @RequestBody QueryForm form, Authentication actor) {
    return ApiResponse.ok(queries.run(form.route(), form.revision(), form.componentId(), form.values(), actor));
  }

  public record QueryForm(@NotBlank @Size(max = 500) String route, @Positive long revision,
      @NotBlank @Size(max = 200) String componentId, @NotEmpty @Size(max = 10) Map<String, Object> values) {}
}
