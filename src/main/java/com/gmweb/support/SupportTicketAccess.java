package com.gmweb.support;

import com.gmweb.model.OperationTask;
import com.gmweb.model.Player;
import com.gmweb.repo.OperationTaskRepository;
import com.gmweb.repo.PaymentTransactionRepository;
import com.gmweb.repo.PlayerRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.service.CommandTaskAccess;
import com.gmweb.service.PlayerDirectory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class SupportTicketAccess {
  private final AuthorizationService authorization;
  private final JdbcTemplate jdbc;
  private final PlayerRepository players;
  private final PaymentTransactionRepository payments;
  private final OperationTaskRepository tasks;
  private final CommandTaskAccess commands;
  private final PlayerDirectory directory;

  public SupportTicketAccess(AuthorizationService authorization, JdbcTemplate jdbc, PlayerRepository players,
      PaymentTransactionRepository payments, OperationTaskRepository tasks, CommandTaskAccess commands, PlayerDirectory directory) {
    this.authorization = authorization;
    this.jdbc = jdbc;
    this.players = players;
    this.payments = payments;
    this.tasks = tasks;
    this.commands = commands;
    this.directory = directory;
  }

  record Actor(long tenant, long id, String name) {}
  record Associations(long player, Long order, Long command) {}
  public record Link(String kind, boolean available, Map<String, Object> record) {}

  Actor actor(boolean write, boolean lockCreator) {
    require("support:read");
    if (write) require("support:write");
    long tenant = TenantContext.require();
    String name = authentication().getName();
    var ids = jdbc.queryForList("SELECT id FROM users WHERE tenant_id=? AND username=? AND enabled=TRUE"
        + (lockCreator ? " FOR UPDATE" : ""), Long.class, tenant, name);
    if (ids.size() != 1) throw new AccessDeniedException("工单用户不可用");
    return new Actor(tenant, ids.get(0), name);
  }

  Associations associations(Actor actor, SupportTicketRequests.Create form) {
    require("players:read");
    Player player = players.findByTenantIdAndId(actor.tenant(), SupportTicketRequests.id(form.playerId())).orElseThrow(SupportTicketAccess::missing);
    Long orderId = null;
    if (form.orderTransactionId() != null) {
      require("payments:read");
      if (!directory.canSearchOrderReference()) throw new AccessDeniedException("Order reference lookup is not permitted");
      var order = payments.findByTenantIdAndTransactionId(actor.tenant(), form.orderTransactionId()).orElseThrow(SupportTicketAccess::missing);
      if (!form.orderTransactionId().equals(order.getTransactionId()) || player.getAccountId() == null
          || !player.getAccountId().equals(order.getPlayerId())) throw missing();
      orderId = order.getId();
    }
    Long commandId = null;
    if (form.commandTaskId() != null) {
      OperationTask task = tasks.findByTenantIdAndId(actor.tenant(), SupportTicketRequests.id(form.commandTaskId())).orElseThrow(SupportTicketAccess::missing);
      commands.require(task, "command:read");
      commandId = task.getId();
    }
    return new Associations(player.getId(), orderId, commandId);
  }

  List<Link> links(SupportTicketStore.Ticket ticket) {
    List<Link> result = new ArrayList<>();
    Player player = permitted("players:read") ? players.findByTenantIdAndId(ticket.tenant(), ticket.player()).orElse(null) : null;
    result.add(player == null ? unavailable("PLAYER") : new Link("PLAYER", true, directory.get(player.getId())));
    if (ticket.order() != null) {
      var order = player != null && permitted("payments:read")
          ? payments.findByTenantIdAndId(ticket.tenant(), ticket.order()).orElse(null) : null;
      result.add(order != null && player.getAccountId() != null && Objects.equals(player.getAccountId(), order.getPlayerId())
          ? new Link("ORDER", true, directory.orderView(order)) : unavailable("ORDER"));
    }
    if (ticket.command() != null) {
      var task = tasks.findByTenantIdAndId(ticket.tenant(), ticket.command()).orElse(null);
      result.add(task != null && commands.covers(task, "command:read")
          ? new Link("COMMAND", true, Map.of("id", Long.toString(task.getId()), "status", task.getStatus())) : unavailable("COMMAND"));
    }
    return List.copyOf(result);
  }

  private boolean permitted(String permission) { return authorization.hasTenantPermission(authentication(), permission); }
  private void require(String permission) { if (!permitted(permission)) throw new AccessDeniedException("Missing tenant support permission"); }
  private static Authentication authentication() { return SecurityContextHolder.getContext().getAuthentication(); }
  private static Link unavailable(String kind) { return new Link(kind, false, Map.of()); }
  private static IllegalArgumentException missing() { return new IllegalArgumentException("关联记录不可用"); }
}
