package com.gmweb.service;

import com.gmweb.model.*;
import com.gmweb.repo.*;
import com.gmweb.security.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.*;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
public class AnalyticsService {
  private final AnalyticsSql sql; private final PlayerEventRepository events; private final PaymentTransactionRepository payments; private final FunnelEventRepository funnels; private final PlayerRepository players; private final JdbcTemplate jdbc;
  public AnalyticsService(PlayerEventRepository e, PaymentTransactionRepository p, FunnelEventRepository f, PlayerRepository pl, JdbcTemplate j, AnalyticsSql sql){this.sql=sql;events=e;payments=p;funnels=f;players=pl;jdbc=j;}
  private long tenant(){return TenantContext.get()==null?1L:TenantContext.require();}
  private void validatePlayer(String id){if(id==null||players.findByTenantIdAndAccountId(tenant(),id).isEmpty())throw new IllegalArgumentException("Player does not belong to tenant");}
  private LocalDateTime[] range(LocalDate from,LocalDate to){if(to==null)to=LocalDate.now();if(from==null)from=to.minusDays(30);if(to.isBefore(from)||from.plusDays(366).isBefore(to))throw new IllegalArgumentException("invalid time window");return new LocalDateTime[]{from.atStartOfDay(),to.plusDays(1).atStartOfDay()};}
  private String eventWhere(String c,String r){return "tenant_id=? AND event_time>=? AND event_time<?"+(has(c)?" AND channel=?":"")+(has(r)?" AND region=?":"");}
  private String paymentWhere(String c,String r){return "tenant_id=? AND transaction_time>=? AND transaction_time<?"+(has(c)?" AND channel=?":"")+(has(r)?" AND region=?":"");}
  private boolean has(String s){return s!=null&&!s.isBlank();}
  private List<Object> args(LocalDateTime[] x,String c,String r){List<Object>a=new ArrayList<>(List.of(tenant(),x[0],x[1]));if(has(c))a.add(c);if(has(r))a.add(r);return a;}
  private String bucket(String granularity, String column) { return sql.bucket(granularity, column); }
  private Object column(Map<String,Object> row,String name){for(var e:row.entrySet())if(e.getKey().equalsIgnoreCase(name))return e.getValue();return null;}
  private LinkedHashMap<String,Object> countRows(String sql,List<Object> args){LinkedHashMap<String,Object> out=new LinkedHashMap<>();for(Map<String,Object> row:jdbc.queryForList(sql,args.toArray()))out.put(String.valueOf(column(row,"bucket")),column(row,"metric_value"));return out;}
  public Map<String,Object> overview(LocalDate from,LocalDate to,String granularity,String c,String r){var x=range(from,to);var a=args(x,c,r);String w=eventWhere(c,r),active="(LOWER(event_name)='login' OR LOWER(event_name)='active')",b=bucket(granularity,"event_time");Map<String,Object>m=new LinkedHashMap<>();m.put("dau",countRows("SELECT "+b+" bucket,COUNT(DISTINCT player_id) AS metric_value FROM player_events WHERE "+w+" AND "+active+" GROUP BY "+b+" ORDER BY bucket",a));m.put("wau",distinctPlayers(x,c,r,7));m.put("mau",distinctPlayers(x,c,r,30));m.put("uniquePlayers",jdbc.queryForObject("SELECT COUNT(DISTINCT player_id) FROM player_events WHERE "+w+" AND "+active,a.toArray(),Long.class));m.put("granularity",granularity==null?"day":granularity.toLowerCase(Locale.ROOT));return m;}
  private long distinctPlayers(LocalDateTime[]x,String c,String r,int days){LocalDateTime start=days==0?x[0]:x[1].minusDays(days);List<Object>a=new ArrayList<>(List.of(tenant(),start,x[1]));if(has(c))a.add(c);if(has(r))a.add(r);String w="tenant_id=? AND event_time>=? AND event_time<?"+(has(c)?" AND channel=?":"")+(has(r)?" AND region=?":"");return jdbc.queryForObject("SELECT COUNT(DISTINCT player_id) FROM player_events WHERE "+w+" AND (LOWER(event_name)='login' OR LOWER(event_name)='active')",a.toArray(),Long.class);}
  public Map<String,Object> revenue(LocalDate from,LocalDate to,String granularity,String c,String r){var x=range(from,to);var a=args(x,c,r);String w=paymentWhere(c,r),ok="(LOWER(status)='success' OR LOWER(status)='paid')";BigDecimal total=jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM payment_transactions WHERE "+w+" AND "+ok,a.toArray(),BigDecimal.class);long orders=jdbc.queryForObject("SELECT COUNT(*) FROM payment_transactions WHERE "+w,a.toArray(),Long.class),success=jdbc.queryForObject("SELECT COUNT(*) FROM payment_transactions WHERE "+w+" AND "+ok,a.toArray(),Long.class);Map<String,Object>m=new LinkedHashMap<>();m.put("revenue",total);m.put("orders",orders);m.put("successfulOrders",success);m.put("paymentSuccessRate",orders==0?0.0:(double)success/orders);m.put("dailyRevenue",trend(from,to,granularity==null?"day":granularity,c,r));return m;}
  public Map<String,Object> trend(LocalDate from,LocalDate to,String granularity,String c,String r){var x=range(from,to);var a=args(x,c,r);String w=paymentWhere(c,r),ok="(LOWER(status)='success' OR LOWER(status)='paid')",b=bucket(granularity,"transaction_time");return new LinkedHashMap<>(countMoney("SELECT "+b+" bucket,COALESCE(SUM(amount),0) AS metric_value FROM payment_transactions WHERE "+w+" AND "+ok+" GROUP BY "+b+" ORDER BY bucket",a));}
  private LinkedHashMap<String,Object> countMoney(String sql,List<Object>a){LinkedHashMap<String,Object>o=new LinkedHashMap<>();for(Map<String,Object>r:jdbc.queryForList(sql,a.toArray()))o.put(String.valueOf(column(r,"bucket")),column(r,"metric_value"));return o;}
  public Map<String,Object> monetization(LocalDate from,LocalDate to,String c,String r){var x=range(from,to);var a=args(x,c,r);String w=paymentWhere(c,r),ok="(LOWER(status)='success' OR LOWER(status)='paid')";BigDecimal rev=jdbc.queryForObject("SELECT COALESCE(SUM(amount),0) FROM payment_transactions WHERE "+w+" AND "+ok,a.toArray(),BigDecimal.class);long pay=jdbc.queryForObject("SELECT COUNT(DISTINCT player_id) FROM payment_transactions WHERE "+w+" AND "+ok,a.toArray(),Long.class);long users=distinctPlayers(x,c,r,0);BigDecimal arpu=users==0?BigDecimal.ZERO:rev.divide(BigDecimal.valueOf(users),4,RoundingMode.HALF_UP),arppu=pay==0?BigDecimal.ZERO:rev.divide(BigDecimal.valueOf(pay),4,RoundingMode.HALF_UP);return Map.of("revenue",rev,"arpu",arpu,"arppu",arppu,"ltv",arppu);}
  public Map<String,Object> cohort(LocalDate from, LocalDate to, String channel, String region) {
    var window = range(from, to);
    String segment = (has(channel) ? " AND channel=?" : "") + (has(region) ? " AND region=?" : "");
    String active = "(LOWER(event_name)='login' OR LOWER(event_name)='active')";
    String firstSeen = "SELECT player_id, MIN(CAST(event_time AS DATE)) first_day FROM player_events "
        + "WHERE tenant_id=? AND " + active + segment + " GROUP BY player_id "
        + "HAVING MIN(CAST(event_time AS DATE))>=? AND MIN(CAST(event_time AS DATE))<?";
    List<Object> parameters = new ArrayList<>();
    parameters.add(tenant());
    if (has(channel)) parameters.add(channel);
    if (has(region)) parameters.add(region);
    parameters.add(window[0].toLocalDate());
    parameters.add(window[1].toLocalDate());
    parameters.addAll(args(window, channel, region));
    String difference = sql.daysBetween("cohort.first_day", "activity.activity_day");
    StringBuilder query = new StringBuilder("SELECT cohort.first_day cohort_date, COUNT(DISTINCT cohort.player_id) size");
    for (int day : new int[] {0, 1, 3, 7, 14, 30}) {
      query.append(", COUNT(DISTINCT CASE WHEN ").append(difference).append("=").append(day)
          .append(" THEN activity.player_id END) d").append(day);
    }
    query.append(" FROM (").append(firstSeen).append(") cohort JOIN (")
        .append("SELECT player_id, CAST(event_time AS DATE) activity_day FROM player_events WHERE ")
        .append(eventWhere(channel, region)).append(" AND ").append(active)
        .append(") activity ON cohort.player_id=activity.player_id GROUP BY cohort.first_day ORDER BY cohort.first_day");
    List<Map<String,Object>> matrix = new ArrayList<>();
    for (var row : jdbc.queryForList(query.toString(), parameters.toArray())) {
      long size = ((Number) column(row, "size")).longValue();
      Map<String,Object> values = new LinkedHashMap<>();
      values.put("cohortDate", column(row, "cohort_date"));
      values.put("size", size);
      for (String day : List.of("d0", "d1", "d3", "d7", "d14", "d30")) {
        values.put(day.toUpperCase(Locale.ROOT), size == 0 ? 0.0 : ((Number) column(row, day)).doubleValue() / size);
      }
      matrix.add(values);
    }
    return Map.of("matrix", matrix, "days", List.of("D0", "D1", "D3", "D7", "D14", "D30"));
  }
  public Map<String,Object> retention(LocalDate f,LocalDate t,String c,String r){Map<String,Object>out=new LinkedHashMap<>();List<Map<String,Object>> rows=(List<Map<String,Object>>)cohort(f,t,c,r).get("matrix");for(String d:List.of("D1","D3","D7","D14","D30")){double total=0,base=0;for(var row:rows){base+=((Number)row.get("size")).doubleValue();total+=((Number)row.get(d)).doubleValue()*((Number)row.get("size")).doubleValue();}out.put(d,base==0?0.0:total/base);}return out;}
  public Map<String,Object> conversion(LocalDate from,LocalDate to,String funnel,String c,String r){var x=range(from,to);List<Object>a=args(x,c,r);String w="tenant_id=? AND event_time>=? AND event_time<?"+(has(c)?" AND channel=?":"")+(has(r)?" AND region=?":"")+(has(funnel)?" AND funnel_name=?":"");if(has(funnel))a.add(funnel);List<Map<String,Object>> rows=jdbc.queryForList("SELECT step_order step,COUNT(DISTINCT player_id) players FROM funnel_events WHERE "+w+" GROUP BY step_order ORDER BY step_order",a.toArray());Map<String,Object>o=new LinkedHashMap<>();long prev=0;for(Map<String,Object>row:rows){long cur=((Number)column(row,"players")).longValue();o.put("step"+column(row,"step"),Map.of("players",cur,"conversionRate",prev==0?1.0:(double)cur/prev));prev=cur;}return o;}
  @Transactional public PlayerEvent event(PlayerEvent x){validatePlayer(x.getPlayerId());x.setTenantId(tenant());return events.save(x);}@Transactional public PaymentTransaction payment(PaymentTransaction x){validatePlayer(x.getPlayerId());x.setTenantId(tenant());return payments.save(x);}@Transactional public FunnelEvent funnel(FunnelEvent x){validatePlayer(x.getPlayerId());x.setTenantId(tenant());return funnels.save(x);}
}
