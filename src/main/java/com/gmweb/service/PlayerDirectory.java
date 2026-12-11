package com.gmweb.service;

import com.gmweb.model.PaymentTransaction;
import com.gmweb.model.Player;
import com.gmweb.repo.PaymentTransactionRepository;
import com.gmweb.repo.PlayerEventRepository;
import com.gmweb.repo.PlayerRepository;
import com.gmweb.security.TenantContext;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PlayerDirectory {
  private static final String PLAYER = "players";
  private static final int HISTORY_SIZE = 20;
  private static final long MAX_SAFE_JSON_INTEGER = 9_007_199_254_740_991L;
  private static final List<String> PLAYER_FIELDS = List.of("id", "tenantId", "accountId", "nickname", "status", "level", "gold");
  private static final List<String> ACTIVITY_FIELDS = List.of("name", "time", "channel", "region");
  private static final List<String> ORDER_FIELDS = List.of("transactionId", "amount", "currency", "status", "time");
  private final PlayerRepository players;
  private final PlayerService playerService;
  private final PlayerEventRepository events;
  private final PaymentTransactionRepository payments;
  private final FieldPolicyService policies;

  public PlayerDirectory(PlayerRepository players, PlayerService playerService, PlayerEventRepository events,
      PaymentTransactionRepository payments, FieldPolicyService policies) {
    this.players = players;
    this.playerService = playerService;
    this.events = events;
    this.payments = payments;
    this.policies = policies;
  }

  @Transactional(readOnly = true)
  public Listing search(String search, int page, int size) {
    String term = search.strip();
    if (term.length() > 100) throw new IllegalArgumentException("玩家搜索最多 100 个字符");
    var paging = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100), Sort.by("id").descending());
    if (paging.getOffset() > Integer.MAX_VALUE) throw new IllegalArgumentException("玩家列表页码无效");
    long tenant = TenantContext.require();
    var rows = term.isEmpty() ? players.findByTenantId(tenant, paging)
        : players.search(tenant, allowed("id") ? id(term) : null, term, nicknamePattern(term),
            allowed("accountId"), allowed("nickname"), paging);
    var project = playerProjection();
    return new Listing(rows.getContent().stream().map(PlayerDirectory::playerFields).map(project).toList(),
        rows.getTotalElements(), rows.getNumber(), rows.getSize());
  }

  @Transactional(readOnly = true)
  public Map<String, Object> get(long id) {
    return view(playerService.get(id));
  }

  @Transactional(readOnly = true)
  public History activity(long id, int page) {
    String account = playerService.get(id).getAccountId();
    var rows = events.findByTenantIdAndPlayerIdOrderByEventTimeDescIdDesc(TenantContext.require(), account, historyPage(page));
    var project = policies.directoryProjection("player_events", ACTIVITY_FIELDS, Map.of());
    return history(rows.map(row -> project.apply(activityFields(row.eventName(), row.eventTime(), row.channel(), row.region()))));
  }

  @Transactional(readOnly = true)
  public History orders(long id, int page) {
    String account = playerService.get(id).getAccountId();
    var rows = payments.findByTenantIdAndPlayerIdOrderByTransactionTimeDescIdDesc(TenantContext.require(), account, historyPage(page));
    var project = policies.directoryProjection("payment_transactions", ORDER_FIELDS, Map.of());
    return history(rows.map(row -> project.apply(
        orderFields(row.transactionId(), row.amount(), row.currency(), row.status(), row.transactionTime()))));
  }

  /** Caller owns the current tenant/player/payment authorization checks. */
  public Map<String, Object> orderView(PaymentTransaction row) {
    return policies.directoryProjection("payment_transactions", ORDER_FIELDS, Map.of())
        .apply(orderFields(row.getTransactionId(), row.getAmount(), row.getCurrency(), row.getStatus(), row.getTransactionTime()));
  }

  public boolean canSearchOrderReference() {
    return policies.directorySearchable("payment_transactions", "transactionId");
  }

  private static Map<String, Object> orderFields(String transactionId, BigDecimal amount, String currency, String status,
      LocalDateTime time) {
    return Map.of(
        "transactionId", transactionId, "amount", amount.toPlainString(),
        "currency", currency, "status", status, "time", time);
  }

  @Transactional
  public Map<String, Object> update(long id, Player input, String actor) {
    return view(playerService.update(id, input, actor));
  }

  private Map<String, Object> view(Player player) {
    return playerProjection().apply(playerFields(player));
  }

  private UnaryOperator<Map<String, Object>> playerProjection() {
    return policies.directoryProjection(PLAYER, PLAYER_FIELDS, Map.of("accountId", "ACCOUNT"));
  }

  private static Map<String, Object> playerFields(Player player) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("id", jsonInteger(player.getId()));
    fields.put("tenantId", player.getTenantId());
    fields.put("accountId", player.getAccountId());
    fields.put("nickname", player.getNickname());
    fields.put("status", player.getStatus());
    fields.put("level", player.getLevel());
    fields.put("gold", jsonInteger(player.getGold()));
    return fields;
  }

  private static Map<String, Object> activityFields(String name, LocalDateTime time, String channel, String region) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("name", name);
    fields.put("time", time);
    fields.put("channel", channel);
    fields.put("region", region);
    return fields;
  }

  private static Object jsonInteger(long value) {
    return value < -MAX_SAFE_JSON_INTEGER || value > MAX_SAFE_JSON_INTEGER ? Long.toString(value) : value;
  }

  private boolean allowed(String field) {
    return policies.directorySearchable(PLAYER, field);
  }

  private static Long id(String term) {
    try { return Long.valueOf(term); }
    catch (NumberFormatException text) { return null; }
  }

  private static String nicknamePattern(String value) {
    return "%" + value.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private static PageRequest historyPage(int page) {
    if (page < 0 || page > Integer.MAX_VALUE / HISTORY_SIZE) throw new IllegalArgumentException("玩家记录页码无效");
    return PageRequest.of(page, HISTORY_SIZE);
  }

  private static History history(Slice<Map<String, Object>> rows) {
    return new History(rows.getContent(), rows.getNumber(), rows.hasNext());
  }

  public record Listing(List<Map<String, Object>> items, long total, int page, int pageSize) {}
  public record History(List<Map<String, Object>> items, int page, boolean hasMore) {}
}
