package com.gmweb.security;
import org.springframework.beans.factory.annotation.Value; import org.springframework.stereotype.Component; import java.time.Instant; import java.util.concurrent.ConcurrentHashMap;
@Component public class AuthRateLimiter {
 private record Bucket(int count, Instant reset){} private final ConcurrentHashMap<String,Bucket> buckets=new ConcurrentHashMap<>(); private final int limit; private final long window;
 public AuthRateLimiter(@Value("${app.auth.rate-limit:10}") int limit,@Value("${app.auth.rate-window-seconds:60}") long window){this.limit=limit;this.window=window;}
 public boolean allow(String key){Instant now=Instant.now(); final boolean[] ok={false}; buckets.compute(key,(k,b)->{if(b==null||b.reset().isBefore(now)){ok[0]=true;return new Bucket(0,now.plusSeconds(window));} ok[0]=b.count()<limit; return b;}); return ok[0];}
 public void recordFailure(String key){Instant now=Instant.now(); buckets.compute(key,(k,b)->{if(b==null||b.reset().isBefore(now)) return new Bucket(1,now.plusSeconds(window)); return new Bucket(b.count()+1,b.reset());});}
 public void reset(String key){buckets.remove(key);}
}
