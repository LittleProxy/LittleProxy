package org.littleshoot.proxy;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.handler.codec.http.HttpRequest;
import java.io.File;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import org.apache.http.HttpHost;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.ssl.SSLContexts;
import org.apache.http.util.EntityUtils;
import org.eclipse.jetty.server.Server;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.littleshoot.proxy.extras.SelfSignedSslEngineSource;
import org.littleshoot.proxy.extras.TestMitmManager;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/**
 * A client that rejects the certificate the {@link MitmManager} issues fails the TLS handshake of a
 * man-in-the-middled {@code CONNECT}. {@link ActivityTracker#clientMitmHandshakeFailed} tells which
 * server it was for, so the proxy can tunnel the client's next connections to it instead (#67).
 */
@Timeout(30)
final class MitmClientHandshakeFailedTest {

  private static final String SERVER_KEY_STORE = "target/littleproxy_keystore.jks";
  private static final String MITM_KEY_STORE = "target/untrusted_mitm_keystore.jks";
  private static final String KEY_STORE_PASSWORD = "Be Your Own Lantern";

  private final Server webServer = TestUtils.startWebServer(true, SERVER_KEY_STORE);
  private final HttpHost httpsTarget =
      new HttpHost("127.0.0.1", TestUtils.findLocalHttpsPort(webServer), "https");

  /** Issues the client a certificate that the client doesn't trust. */
  private final MitmManager mitmManager =
      new TestMitmManager() {
        private final SelfSignedSslEngineSource untrustedSource =
            new SelfSignedSslEngineSource(MITM_KEY_STORE, true, true);

        @Override
        public SSLEngine clientSslEngineFor(HttpRequest httpRequest, SSLSession serverSslSession) {
          return untrustedSource.newSslEngine();
        }
      };

  /** The {@code CONNECT} targets the clients failed the MITM handshake for. */
  private final Set<String> noMitm = ConcurrentHashMap.newKeySet();

  private final Queue<String> failures = new ConcurrentLinkedQueue<>();
  private final CountDownLatch handshakeFailed = new CountDownLatch(1);

  @Nullable private HttpProxyServer proxyServer;

  @AfterEach
  void tearDown() throws Exception {
    try {
      if (proxyServer != null) {
        proxyServer.abort();
      }
    } finally {
      webServer.stop();
    }
  }

  @Test
  void reportsClientHandshakeFailureSoThatLaterConnectionsCanBeTunneled() throws Exception {
    int proxyPort = startProxy();
    String connectTarget = httpsTarget.toHostString();

    try (CloseableHttpClient client = clientTrustingOnlyTheServer(proxyPort)) {
      assertThatThrownBy(() -> execute(client))
          .as("the client must reject the MITM certificate")
          .isInstanceOf(SSLException.class);

      assertThat(handshakeFailed.await(10, SECONDS)).isTrue();
      assertThat(failures).containsExactly("CONNECT " + connectTarget + " -> " + connectTarget);
      assertThat(noMitm).containsExactly(connectTarget);

      assertThat(execute(client))
          .as("the next connection must be tunneled, so the client sees the server's certificate")
          .isEqualTo("Received 0 bytes\n");
    }

    assertThat(failures).as("the tunneled connection must not be reported").hasSize(1);
  }

  private int startProxy() {
    HttpProxyServer server =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withManInTheMiddle(mitmManager)
            .withFiltersSource(
                new HttpFiltersSourceAdapter() {
                  @Override
                  public HttpFilters filterRequest(HttpRequest originalRequest) {
                    return new HttpFiltersAdapter(originalRequest) {
                      @Override
                      public boolean proxyToServerAllowMitm() {
                        return !noMitm.contains(originalRequest.uri());
                      }
                    };
                  }
                })
            .plusActivityTracker(
                new ActivityTrackerAdapter() {
                  @Override
                  public void clientMitmHandshakeFailed(
                      FullFlowContext flowContext, HttpRequest connectRequest, Throwable cause) {
                    throw new IllegalStateException("must not keep later trackers from running");
                  }
                })
            .plusActivityTracker(
                new ActivityTrackerAdapter() {
                  @Override
                  public void clientMitmHandshakeFailed(
                      FullFlowContext flowContext, HttpRequest connectRequest, Throwable cause) {
                    noMitm.add(flowContext.getServerHostAndPort());
                    failures.add(
                        connectRequest.method()
                            + " "
                            + connectRequest.uri()
                            + " -> "
                            + flowContext.getServerHostAndPort());
                    handshakeFailed.countDown();
                  }
                })
            .start();
    proxyServer = server;
    return server.getListenAddress().getPort();
  }

  private String execute(CloseableHttpClient client) throws Exception {
    HttpGet request = new HttpGet("/");
    request.setConfig(TestUtils.REQUEST_TIMEOUT_CONFIG);
    try (CloseableHttpResponse response = client.execute(httpsTarget, request)) {
      assertThat(response.getStatusLine().getStatusCode()).isEqualTo(200);
      return EntityUtils.toString(response.getEntity());
    }
  }

  /** A client whose only trusted certificate is the web server's own. */
  private static CloseableHttpClient clientTrustingOnlyTheServer(int proxyPort) throws Exception {
    return HttpClients.custom()
        .setSSLContext(
            SSLContexts.custom()
                .loadTrustMaterial(new File(SERVER_KEY_STORE), KEY_STORE_PASSWORD.toCharArray())
                .build())
        .setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE)
        .setProxy(new HttpHost("127.0.0.1", proxyPort))
        .build();
  }
}
