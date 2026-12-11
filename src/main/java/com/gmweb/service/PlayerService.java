package com.gmweb.service;

import com.gmweb.model.Player;
import com.gmweb.repo.PlayerRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PlayerService {
  private final PlayerRepository players;
  private final AuditService audit;
  public PlayerService(PlayerRepository players, AuditService audit) { this.players = players; this.audit = audit; }
  private long tenant() { return TenantContext.get() == null ? 1L : TenantContext.require(); }
  public Player get(long id) { return players.findByTenantIdAndId(tenant(), id).orElseThrow(() -> new IllegalArgumentException("Player not found")); }
  @Transactional public Player update(long id, Player input, String operator) { Player p=get(id); p.setStatus(input.getStatus()); p.setLevel(input.getLevel()); p.setGold(input.getGold()); Player saved=players.save(p); audit.record(operator, "PLAYER_UPDATE", String.valueOf(id), "status="+saved.getStatus()); return saved; }
  public boolean belongsToCurrentTenant(String accountId) { return accountId != null && players.findByTenantIdAndAccountId(tenant(), accountId).isPresent(); }
}
