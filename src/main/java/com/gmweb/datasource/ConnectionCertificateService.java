package com.gmweb.datasource;

import com.gmweb.model.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import javax.net.ssl.*;
import org.springframework.stereotype.Service;

/**
 * On-demand TLS certificate inspection for a connection: opens a direct TLS handshake to the
 * configured endpoint and reads the peer certificate's expiry. Supported only for connector
 * protocols that negotiate TLS directly on the data port; protocol-upgrade types (MySQL, MongoDB,
 * PostgreSQL/Timescale) upgrade to TLS only after their own handshake and report UNSUPPORTED
 * rather than a misleading handshake failure.
 */
@Service
public class ConnectionCertificateService {
  /** Connections below this many remaining days are highlighted as expiring soon. */
  public static final int EXPIRY_WARNING_DAYS = 30;
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());
  private final DataConnectionService connections;

  public ConnectionCertificateService(DataConnectionService connections) { this.connections = connections; }

  public CertificateInfo inspect(long id) {
    DataSource source = connections.require(id);
    ConnectionSettings settings = connections.settings(source);
    if (!settings.tls()) return CertificateInfo.notApplicable("该连接未启用 TLS，无需证书检查");
    return switch (settings.databaseType()) {
      case ELASTICSEARCH, CLICKHOUSE -> directTls(settings);
      case HTTP_JSON -> CertificateInfo.unsupported("HTTP 接口连接的地址来自接入登记，暂未接入证书检查");
      case MYSQL, MONGODB, TIMESCALEDB -> CertificateInfo.unsupported(
          "该数据库协议在完成自身握手后才升级 TLS，暂不支持直连证书检查");
    };
  }

  private CertificateInfo directTls(ConnectionSettings settings) {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[]{READ_ONLY_TRUST}, new SecureRandom());
      try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
        int timeoutMs = Math.max(1, settings.timeoutSeconds()) * 1000;
        socket.connect(new InetSocketAddress(settings.host(), settings.port()), timeoutMs);
        socket.setSoTimeout(timeoutMs);
        socket.startHandshake();
        X509Certificate certificate = (X509Certificate) socket.getSession().getPeerCertificates()[0];
        return infoOf(certificate);
      } catch (IOException handshakeFailure) {
        return CertificateInfo.error("无法与端点完成 TLS 握手：" + handshakeFailure.getClass().getSimpleName());
      }
    } catch (Exception e) {
      return CertificateInfo.error("证书检查失败：" + e.getClass().getSimpleName());
    }
  }

  /** Visible for tests: converts a certificate into the API view without any socket I/O. */
  static CertificateInfo infoOf(X509Certificate certificate) {
    Instant notAfter = certificate.getNotAfter().toInstant();
    long days = Duration.between(Instant.now(), notAfter).toDays();
    String status = days <= 0 ? CertificateInfo.EXPIRED : days <= EXPIRY_WARNING_DAYS ? CertificateInfo.EXPIRING_SOON : CertificateInfo.VALID;
    return new CertificateInfo(true, status,
        certificate.getSubjectX500Principal().getName(), certificate.getIssuerX500Principal().getName(),
        DATE.format(certificate.getNotBefore().toInstant()), DATE.format(notAfter), days, null);
  }

  /**
   * Certificate reading must never fail on untrusted or expired certificates — trust validation is
   * the job of each data connector with its own policy, not of this read-only inspection.
   */
  private static final TrustManager READ_ONLY_TRUST = new X509TrustManager() {
    @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
    @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
  };

  public record CertificateInfo(boolean supported, String status, String subject, String issuer,
      String notBefore, String notAfter, Long daysRemaining, String message) {
    public static final String VALID = "VALID";
    public static final String EXPIRING_SOON = "EXPIRING_SOON";
    public static final String EXPIRED = "EXPIRED";
    public static final String NOT_APPLICABLE = "NOT_APPLICABLE";
    public static final String UNSUPPORTED = "UNSUPPORTED";
    public static final String ERROR = "ERROR";
    public static CertificateInfo notApplicable(String message) { return new CertificateInfo(false, NOT_APPLICABLE, null, null, null, null, null, message); }
    public static CertificateInfo unsupported(String message) { return new CertificateInfo(false, UNSUPPORTED, null, null, null, null, null, message); }
    public static CertificateInfo error(String message) { return new CertificateInfo(true, ERROR, null, null, null, null, null, message); }
  }
}
