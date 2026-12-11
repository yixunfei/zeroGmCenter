package com.gmweb.web;

import com.gmweb.model.ScheduledJob;
import com.gmweb.model.ScheduledJobRun;
import com.gmweb.security.AuthorizationService;
import com.gmweb.service.ScheduledJobService;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/scheduled-jobs")
public class ScheduledJobController {
  private final ScheduledJobService jobs;
  private final AuthorizationService authorization;
  public ScheduledJobController(ScheduledJobService jobs, AuthorizationService authorization) { this.jobs=jobs; this.authorization=authorization; }
  private void require(String permission){authorization.require(SecurityContextHolder.getContext().getAuthentication(),permission);}
  private String actor(Principal p){return p==null?"system":p.getName();}
  @GetMapping public ApiResponse<List<ScheduledJob>> list(){require("config:read");return ApiResponse.ok(jobs.list());}
  @PostMapping public ApiResponse<ScheduledJob> create(@RequestBody Map<String,Object>b,Principal p){require("config:write");return ApiResponse.ok(jobs.save(null,b,actor(p)));}
  @PutMapping("/{id}") public ApiResponse<ScheduledJob> update(@PathVariable long id,@RequestBody Map<String,Object>b,Principal p){require("config:write");return ApiResponse.ok(jobs.save(id,b,actor(p)));}
  @PostMapping("/{id}/enable") public ApiResponse<ScheduledJob> enable(@PathVariable long id,@RequestParam(defaultValue="true")boolean enabled,Principal p){require("config:write");return ApiResponse.ok(jobs.toggle(id,enabled,actor(p)));}
  @DeleteMapping("/{id}") public ApiResponse<Void> delete(@PathVariable long id,Principal p){require("config:write");jobs.delete(id,actor(p));return ApiResponse.ok(null);}
  @PostMapping("/{id}/run") public ApiResponse<ScheduledJobRun> run(@PathVariable long id,Principal p){require("config:write");return ApiResponse.ok(jobs.trigger(id,actor(p)));}
  @PostMapping("/runs/{runId}/export-wait/resolve") public ApiResponse<ScheduledJobRun> resolveExportWait(@PathVariable long runId,@RequestBody Map<String,Object> body,Principal p){
    require("config:write");
    String reason=String.valueOf(body.get("reason"));
    return ApiResponse.ok(jobs.resolveExportWait(runId, actor(p), reason));
  }
  @GetMapping("/{id}/runs") public ApiResponse<List<ScheduledJobRun>> history(@PathVariable long id){require("config:read");return ApiResponse.ok(jobs.history(id));}
  @GetMapping("/{id}/next-run") public ApiResponse<Map<String,Object>> next(@PathVariable long id){require("config:read");return ApiResponse.ok(jobs.nextRun(id));}
}
