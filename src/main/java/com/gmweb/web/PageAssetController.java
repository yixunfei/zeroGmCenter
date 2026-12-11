package com.gmweb.web;

import com.gmweb.service.PageAssetService;
import com.gmweb.service.PageAssetService.*;
import com.gmweb.service.PageAssetImpact;
import jakarta.validation.Valid;
import java.security.Principal;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/page-assets")
@PreAuthorize("@authorizationService.has(authentication, 'config:read')")
public class PageAssetController {
  private final PageAssetService assets;

  public PageAssetController(PageAssetService assets) {
    this.assets = assets;
  }

  @GetMapping
  public ApiResponse<Catalog> list(@RequestParam(defaultValue = "") String search, @RequestParam(defaultValue = "0") int page,
      Principal principal) {
    return ApiResponse.ok(assets.list(principal.getName(), search, page));
  }

  @GetMapping("/{id}/revisions")
  public ApiResponse<List<Revision>> revisions(@PathVariable long id, Principal principal) {
    return ApiResponse.ok(assets.history(id, principal.getName()));
  }

  @GetMapping("/{id}/revisions/{version}")
  public ApiResponse<Content> content(@PathVariable long id, @PathVariable long version, Principal principal) {
    return ApiResponse.ok(assets.content(id, version, principal.getName()));
  }

  @GetMapping("/{id}/impact")
  public ApiResponse<PageAssetImpact.Result> impact(@PathVariable long id, @RequestParam(defaultValue = "0") long afterPageId,
      Principal principal) {
    return ApiResponse.ok(assets.impact(id, afterPageId, principal.getName()));
  }

  @PostMapping
  @PreAuthorize("@authorizationService.has(authentication, 'config:write')")
  public ApiResponse<Summary> create(@Valid @RequestBody Form form, Principal principal) {
    return ApiResponse.ok(assets.save(null, form, principal.getName()));
  }

  @PutMapping("/{id}")
  @PreAuthorize("@authorizationService.has(authentication, 'config:write')")
  public ApiResponse<Summary> update(@PathVariable long id, @Valid @RequestBody Form form, Principal principal) {
    return ApiResponse.ok(assets.save(id, form, principal.getName()));
  }
}
