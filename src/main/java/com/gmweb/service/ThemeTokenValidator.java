package com.gmweb.service;

import org.springframework.stereotype.Component;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

@Component
public class ThemeTokenValidator {
  private static final Pattern COLOR=Pattern.compile("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?");
  private static final Set<String> FONTS=Set.of("system","Inter","Noto Sans SC","DM Sans");
  private static final Set<String> DENSITIES=Set.of("compact","comfortable");
  static final List<String> NAVIGATION=List.of("dashboard","players","support-tickets","users","tasks","approvals","export-approvals","mails","announcements","redeem-codes","regions","data-mutations","audit","connections","secrets","data-sources","sdk-integrations","api-definitions","api-parameters","module-bindings","pages","analytics","scheduled-jobs","platform","resource","query","command","export","workflow","connector","security");
  public void validate(Map<String,Object> value){
    if(value==null)throw new IllegalArgumentException("theme is required");
    Object version=value.getOrDefault("schemaVersion",1); if(!(version instanceof Number n)||n.intValue()!=1)throw new IllegalArgumentException("schemaVersion must be 1");
    text(value,"displayName",120); text(value,"loginTitle",160); text(value,"loginSubtitle",300);
    color(value,"primaryColor"); color(value,"secondaryColor");
    String font=String.valueOf(value.getOrDefault("fontFamily","system")); if(!FONTS.contains(font))throw new IllegalArgumentException("fontFamily is not allowed");
    String density=String.valueOf(value.getOrDefault("density","comfortable")); if(!DENSITIES.contains(density))throw new IllegalArgumentException("density is not allowed");
    for(String key:List.of("logoUrl","lightLogoUrl","faviconUrl")) asset(value,key);
    Object nav=value.get("navigation"); if(nav instanceof Collection<?> c){if(c.size()>NAVIGATION.size())throw new IllegalArgumentException("navigation is too large");for(Object x:c)if(!NAVIGATION.contains(String.valueOf(x)))throw new IllegalArgumentException("navigation item is not allowed");}
    String serialized=value.toString().toLowerCase(Locale.ROOT); if(serialized.contains("<")||serialized.contains(">")||serialized.contains("javascript:")||serialized.contains("data:")||serialized.contains("url(")||serialized.contains("expression")||serialized.contains("<script"))throw new IllegalArgumentException("unsafe theme content");
  }
  private void text(Map<String,Object> v,String k,int max){if(v.containsKey(k)&&String.valueOf(v.get(k)).length()>max)throw new IllegalArgumentException(k+" is too long");}
  private void color(Map<String,Object> v,String k){if(v.containsKey(k)&&!COLOR.matcher(String.valueOf(v.get(k))).matches())throw new IllegalArgumentException(k+" must be a hex color");}
  private void asset(Map<String,Object> v,String k){if(!v.containsKey(k)||v.get(k)==null)return;String x=String.valueOf(v.get(k));if(x.length()>500)throw new IllegalArgumentException(k+" is too long");if(x.startsWith("/assets/"))return;try{URI u=URI.create(x);if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null)throw new IllegalArgumentException(k+" must be a relative asset or HTTPS URL");}catch(IllegalArgumentException e){throw e;}catch(Exception e){throw new IllegalArgumentException(k+" is invalid");}}
}
