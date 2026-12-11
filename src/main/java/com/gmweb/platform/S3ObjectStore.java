package com.gmweb.platform;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * S3-compatible object storage (AWS S3, MinIO, Aliyun OSS S3 endpoint) using AWS
 * Signature Version 4 (roadmap OPS-001).
 *
 * <p>Enabled with `app.platform.object-store.kind=S3`. Buckets are not created implicitly;
 * a missing bucket fails loudly at write time instead of silently losing an export.
 */
@Component
@ConditionalOnProperty(name = "app.platform.object-store.kind", havingValue = "S3")
public class S3ObjectStore implements ObjectStore {
  private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
      .withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
  private static final String EMPTY_PAYLOAD_HASH =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final String endpoint;
  private final String bucket;
  private final String region;
  private final String accessKey;
  private final String secretKey;

  public S3ObjectStore(@Value("${app.platform.object-store.endpoint}") String endpoint,
      @Value("${app.platform.object-store.bucket}") String bucket,
      @Value("${app.platform.object-store.region:us-east-1}") String region,
      @Value("${app.platform.object-store.access-key}") String accessKey,
      @Value("${app.platform.object-store.secret-key}") String secretKey) {
    this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
    this.bucket = bucket;
    this.region = region;
    this.accessKey = accessKey;
    this.secretKey = secretKey;
  }

  @Override
  public StoredObject put(String key, byte[] content, String contentType) {
    URI uri = objectUri(key);
    byte[] payloadHash = sha256(content);
    HttpRequest request = signed("PUT", uri, contentType == null ? "application/octet-stream" : contentType,
        payloadHash, content);
    HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
    if (response.statusCode() / 100 != 2) throw new IllegalStateException("Object store rejected the write: " + response.statusCode());
    return new StoredObject(key, content.length, contentType);
  }

  @Override
  public InputStream open(String key) {
    return new ByteArrayInputStream(read(key));
  }

  @Override
  public byte[] read(String key) {
    HttpRequest request = signed("GET", objectUri(key), null, hexToBytes(EMPTY_PAYLOAD_HASH), new byte[0]);
    HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() / 100 != 2) throw new IllegalArgumentException("Object not found: " + key);
    return response.body();
  }

  @Override
  public boolean exists(String key) {
    HttpRequest request = signed("HEAD", objectUri(key), null, hexToBytes(EMPTY_PAYLOAD_HASH), new byte[0]);
    return send(request, HttpResponse.BodyHandlers.discarding()).statusCode() / 100 == 2;
  }

  @Override
  public void delete(String key) {
    HttpRequest request = signed("DELETE", objectUri(key), null, hexToBytes(EMPTY_PAYLOAD_HASH), new byte[0]);
    send(request, HttpResponse.BodyHandlers.discarding());
  }

  @Override
  public String signedUrl(String key, Duration ttl) {
    long expires = Math.max(1, ttl == null ? 900 : ttl.toSeconds());
    Instant now = Instant.now();
    String dateTime = AMZ_DATE.format(now);
    String date = DATE_STAMP.format(now);
    String credential = accessKey + "/" + date + "/" + region + "/s3/aws4_request";
    URI uri = objectUri(key);
    String canonicalQuery = "X-Amz-Algorithm=AWS4-HMAC-SHA256"
        + "&X-Amz-Credential=" + uriEncode(credential)
        + "&X-Amz-Date=" + dateTime
        + "&X-Amz-Expires=" + expires
        + "&X-Amz-SignedHeaders=host";
    String canonicalRequest = "GET\n" + uri.getRawPath() + "\n" + canonicalQuery + "\nhost:" + uri.getHost() + "\n\nhost\nUNSIGNED-PAYLOAD";
    String signature = signature(date, dateTime, sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
    return uri + "?" + canonicalQuery + "&X-Amz-Signature=" + signature;
  }

  @Override
  public String provider() {
    return "S3";
  }

  private URI objectUri(String key) {
    if (key == null || key.isBlank() || key.contains("..") || key.contains("\\") || key.startsWith("/"))
      throw new IllegalArgumentException("Object key is invalid");
    return URI.create(endpoint + "/" + bucket + "/" + key);
  }

  private HttpRequest signed(String method, URI uri, String contentType, byte[] payloadHash, byte[] body) {
    Instant now = Instant.now();
    String dateTime = AMZ_DATE.format(now);
    String date = DATE_STAMP.format(now);
    String payloadHashHex = toHex(payloadHash);
    StringBuilder canonicalHeaders = new StringBuilder();
    List<String> signedHeaderNames = new ArrayList<>();
    canonicalHeaders.append("host:").append(uri.getHost()).append('\n');
    signedHeaderNames.add("host");
    if (contentType != null) {
      canonicalHeaders.append("content-type:").append(contentType).append('\n');
      signedHeaderNames.add("content-type");
    }
    canonicalHeaders.append("x-amz-content-sha256:").append(payloadHashHex).append('\n');
    signedHeaderNames.add("x-amz-content-sha256");
    canonicalHeaders.append("x-amz-date:").append(dateTime).append('\n');
    signedHeaderNames.add("x-amz-date");
    String signedHeaders = String.join(";", signedHeaderNames);
    String canonicalRequest = method + "\n" + uri.getRawPath() + "\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n"
        + payloadHashHex;
    String signature = signature(date, dateTime, sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
    String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + date + "/" + region + "/s3/aws4_request, "
        + "SignedHeaders=" + signedHeaders + ", Signature=" + signature;
    HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
        .header("x-amz-date", dateTime)
        .header("x-amz-content-sha256", payloadHashHex)
        .header("Authorization", authorization);
    if (contentType != null) builder.header("Content-Type", contentType);
    if (body.length == 0) builder.method(method, HttpRequest.BodyPublishers.noBody());
    else builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
    return builder.build();
  }

  private String signature(String date, String dateTime, String canonicalRequestHash) {
    String scope = date + "/" + region + "/s3/aws4_request";
    String stringToSign = "AWS4-HMAC-SHA256\n" + dateTime + "\n" + scope + "\n" + canonicalRequestHash;
    byte[] key = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
    key = hmac(key, region);
    key = hmac(key, "s3");
    key = hmac(key, "aws4_request");
    return toHex(hmac(key, stringToSign));
  }

  private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
    try {
      return http.send(request, handler);
    } catch (Exception e) {
      throw new IllegalStateException("Object store is unreachable", e);
    }
  }

  private static byte[] hmac(byte[] key, String value) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] sha256(byte[] content) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(content);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static String sha256Hex(byte[] content) {
    return toHex(sha256(content));
  }

  private static String toHex(byte[] bytes) {
    StringBuilder builder = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) builder.append(String.format(Locale.ROOT, "%02x", b));
    return builder.toString();
  }

  private static byte[] hexToBytes(String hex) {
    byte[] out = new byte[hex.length() / 2];
    for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
    return out;
  }

  private static String uriEncode(String value) {
    return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
  }
}
