package com.gmweb.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Serves the client entry point when a browser opens or refreshes a React route. */
@Controller
public class SpaController {
  @GetMapping({"/", "/login", "/dashboard", "/players", "/players/{id}", "/users", "/tasks", "/approvals",
      "/export-approvals",
      "/support-tickets", "/support-tickets/new", "/support-tickets/{id}",
      "/mail", "/notices", "/codes", "/servers", "/mutations", "/audit", "/integrations", "/secrets",
      "/data-sources", "/sdk-integrations", "/api-definitions", "/api-parameters", "/module-bindings",
      "/pages", "/analytics",
      "/games", "/environments", "/teams", "/quotas", "/resources", "/releases",
      "/queries", "/exports", "/commands", "/fields", "/mfa",
      "/workflows", "/connectors", "/billing", "/usage", "/licensing", "/tenant-settings",
      "/custom/**"})
  public String index() { return "forward:/index.html"; }
}
