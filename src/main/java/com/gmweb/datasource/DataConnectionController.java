package com.gmweb.datasource;

import com.gmweb.datasource.DataContract.*;
import com.gmweb.security.AuthorizationService;
import com.gmweb.web.ApiResponse;
import jakarta.validation.Valid;
import java.security.Principal;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** Connection inspection is an administrator capability; operational reads use scoped dataset routes. */
@RestController
@RequestMapping("/api/data-platform/connections")
@PreAuthorize("hasRole('ADMIN') and @authorizationService.has(authentication, 'config:write')")
public class DataConnectionController {
  private final DataConnectionService connections;
  private final DataAccessService access;
  private final ConnectorCatalog catalog;
  private final ConnectionMetadataService metadata;
  private final ConnectionCertificateService certificates;
  public DataConnectionController(DataConnectionService connections, DataAccessService access, ConnectorCatalog catalog,
      ConnectionMetadataService metadata, ConnectionCertificateService certificates) {
    this.connections = connections; this.access = access; this.catalog = catalog;
    this.metadata = metadata; this.certificates = certificates;
  }
  @GetMapping public ApiResponse<List<ConnectionView>> list() { return ApiResponse.ok(connections.list()); }
  @GetMapping("/capabilities") public ApiResponse<List<Capability>> capabilities() { return ApiResponse.ok(catalog.capabilities()); }
  @PostMapping public ApiResponse<ConnectionView> create(@Valid @RequestBody ConnectionForm form, Principal principal) {
    return ApiResponse.ok(connections.save(null, form, principal.getName()));
  }
  @PutMapping("/{id}") public ApiResponse<ConnectionView> update(@PathVariable long id, @Valid @RequestBody ConnectionForm form, Principal principal) {
    return ApiResponse.ok(connections.save(id, form, principal.getName()));
  }
  @PutMapping("/{id}/credentials") public ApiResponse<ConnectionView> rotateCredentials(@PathVariable long id, @Valid @RequestBody CredentialForm form, Principal principal) {
    return ApiResponse.ok(connections.rotateCredentials(id, form.password(), form.version(), principal.getName()));
  }
  @DeleteMapping("/{id}") public ApiResponse<Void> delete(@PathVariable long id, @RequestParam long version, Principal principal) {
    connections.delete(id, version, principal.getName()); return ApiResponse.ok(null);
  }
  @GetMapping("/{id}/references") public ApiResponse<ConnectionReferences> references(@PathVariable long id) {
    return ApiResponse.ok(connections.references(id));
  }
  @PostMapping("/{id}/test") public ApiResponse<Probe> test(@PathVariable long id, Principal principal) { return ApiResponse.ok(access.test(id, principal.getName())); }
  @GetMapping("/{id}/history") public ApiResponse<List<ConnectionCheck>> history(@PathVariable long id) { return ApiResponse.ok(access.history(id)); }
  @GetMapping("/{id}/metadata-diff") public ApiResponse<MetadataDiffResult.View> metadataDiff(@PathVariable long id) {
    return ApiResponse.ok(metadata.diff(id));
  }
  @GetMapping("/{id}/certificate") public ApiResponse<ConnectionCertificateService.CertificateInfo> certificate(@PathVariable long id) {
    return ApiResponse.ok(certificates.inspect(id));
  }
  @GetMapping("/{id}/objects") public ApiResponse<List<DataObject>> objects(@PathVariable long id) { return ApiResponse.ok(access.objects(id)); }
  @GetMapping("/{id}/fields") public ApiResponse<List<Field>> fields(@PathVariable long id, @RequestParam(defaultValue = "") String namespace, @RequestParam String object) {
    return ApiResponse.ok(access.fields(id, namespace, object));
  }
  @PostMapping("/{id}/preview") public ApiResponse<ReadResult> preview(@PathVariable long id, @Valid @RequestBody ReadRequest request, Principal principal) {
    return ApiResponse.ok(access.read(id, request, principal.getName()));
  }
}
