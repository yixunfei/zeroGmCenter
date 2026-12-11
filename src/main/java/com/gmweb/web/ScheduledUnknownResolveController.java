package com.gmweb.web;

import com.gmweb.service.*;
import com.gmweb.security.AuthorizationService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import static com.gmweb.service.ScheduledUnknownResolveException.Reason.*;
import static com.gmweb.service.ScheduledUnknownResolveException.invalid;

@RestController
public class ScheduledUnknownResolveController {
  public record Resolution(long runId,String status,Instant finishedAt) {}
  private final ScheduledUnknownResolveService service;
  private final AuthorizationService authorization;
  private final ScheduledUnknownResolveErrorMapper errors;
  public ScheduledUnknownResolveController(ScheduledUnknownResolveService service, AuthorizationService authorization,ScheduledUnknownResolveErrorMapper errors) {
    this.service=service;this.authorization=authorization;this.errors=errors;
  }
  @PostMapping("/api/scheduled-jobs/runs/{runId}/resolve")
  public ApiResponse<Resolution> resolve(@PathVariable String runId,HttpServletRequest request) throws java.io.IOException {
    var identity=ScheduledUnknownResolveIdentity.current();
    authorization.require(SecurityContextHolder.getContext().getAuthentication(),"config:write");
    long id=ScheduledUnknownResolveRequest.runId(runId);
    if(request.getQueryString()!=null) throw invalid(UNKNOWN_PARAMETER);
    for(String name:new String[]{"X-Game","X-Environment","X-Zone"})
      if(Collections.list(request.getHeaders(name)).stream().anyMatch(v->!v.isBlank())) throw invalid(UNSUPPORTED_SCOPE_HEADER);
    try {
      MediaType type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());
      if(!"application".equals(type.getType()) || !"json".equals(type.getSubtype())
          || type.getParameters().keySet().stream().anyMatch(k->!"charset".equals(k))
          || type.getCharset()!=null && !StandardCharsets.UTF_8.equals(type.getCharset())) throw invalid(UNSUPPORTED_MEDIA_TYPE);
    } catch(IllegalArgumentException e) { throw invalid(UNSUPPORTED_MEDIA_TYPE); }
    var input=ScheduledUnknownResolveRequest.parse(request.getInputStream());
    var result=service.resolve(identity,id,input.fencingToken(),input.outcome(),input.reason());
    return ApiResponse.ok(new Resolution(result.getId(),result.getStatus(),result.getFinishedAt()));
  }
  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiResponse<Void>> failure(Exception e, jakarta.servlet.http.HttpServletResponse response) throws Exception {
    Throwable actual=errors.unwrap(e);
    if(response.isCommitted() || actual instanceof java.io.IOException || actual instanceof Error
        || actual instanceof jakarta.servlet.ServletException) throw e;
    return errors.map(e,SecurityContextHolder.getContext().getAuthentication());
  }
}
