package com.gmweb.routing;

import static com.gmweb.routing.DatasetMetadataContract.*;

import com.gmweb.routing.RoutingContract.Context;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import java.security.Principal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/data-platform")
public class DatasetMetadataController {
  private final DatasetMetadataService metadata;

  public DatasetMetadataController(DatasetMetadataService metadata) {
    this.metadata = metadata;
  }

  @GetMapping("/datasets/{id}/metadata")
  @PreAuthorize("hasRole('ADMIN') and @authorizationService.has(authentication, 'config:write')")
  public ApiResponse<EditView> edit(@PathVariable long id) {
    return ApiResponse.ok(metadata.editable(id));
  }

  @PutMapping("/datasets/{id}/metadata")
  @PreAuthorize("hasRole('ADMIN') and @authorizationService.has(authentication, 'config:write')")
  public ApiResponse<EditView> save(@PathVariable long id, @Valid @RequestBody Update update, Principal actor) {
    return ApiResponse.ok(metadata.save(id, update, actor.getName()));
  }

  @PostMapping("/read/{id}/metadata")
  @PreAuthorize("@authorizationService.has(authentication, 'query:read')")
  public ApiResponse<ReadView> read(@PathVariable long id, @Valid @RequestBody Context context) {
    return ApiResponse.ok(metadata.readable(id, context));
  }
}
