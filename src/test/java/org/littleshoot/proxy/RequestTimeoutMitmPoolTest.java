package org.littleshoot.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpRequest;
import java.io.IOException;
import java.time.Duration;
import org.apache.http.HttpHost;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.eclipse.jetty.server.Server;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.littleshoot.proxy.extras.TestMitmManager;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/**
 * {@link HttpFilters#requestTimeout()} with shared MITM connections pooled per client session
 * (without {@link HttpProxyServerBootstrap#withPoolPerRequestInMitm(boolean)}): such a connection
 * goes back to the pool when its client disconnects, but must not while the response to a timed-out
 * request is still on its way: the next client to borrow it would wait behind that response, or get
 * it.
 */
@Timeout(60)
final class RequestTimeoutMitmPoolTest {

  /** {@link ReadRequestBodyHandler} doesn't answer requests to this path for 90 seconds. */
  private static final String HANGING_PATH = "/hang";

  private final Server webServer =
      TestUtils.startWebServer(true, "target/littleproxy_keystore.jks");
  private final HttpHost httpsTarget =
      new HttpHost("127.0.0.1", TestUtils.findLocalHttpsPort(webServer), "https");

  private final HttpProxyServer proxyServer =
      DefaultHttpProxyServer.bootstrap()
          .withPort(0)
          .withManInTheMiddle(new TestMitmManager())
          .withSharedServerConnectionPool(true)
          .withPoolSharedMitmConnections(true)
          .withMaxConnectionsPerHost(1)
          .withFiltersSource(
              new HttpFiltersSourceAdapter() {
                @Override
                public HttpFilters filterRequest(
                    HttpRequest originalRequest, ChannelHandlerContext ctx) {
                  return new HttpFiltersAdapter(originalRequest, ctx) {
                    @Override
                    public @Nullable Duration requestTimeout() {
                      return originalRequest.uri().endsWith(HANGING_PATH)
                          ? Duration.ofMillis(500)
                          : null;
                    }
                  };
                }
              })
          .start();

  @AfterEach
  void tearDown() throws Exception {
    try {
      proxyServer.abort();
    } finally {
      webServer.stop();
    }
  }

  @Test
  void closesConnectionOfTimedOutRequestInsteadOfReleasingIt() throws Exception {
    try (CloseableHttpClient client = newClient()) {
      assertThat(get(client, HANGING_PATH)).startsWith("504 ");
    }
    TestUtils.awaitEmptyConnectionPool(proxyServer);

    try (CloseableHttpClient client = newClient()) {
      assertThat(get(client, "/")).isEqualTo("200 Received 0 bytes\n");
    }
  }

  private CloseableHttpClient newClient() {
    return TestUtils.buildHttpClient(
        true, true, proxyServer.getListenAddress().getPort(), null, null);
  }

  /** The status code and body of the response, separated by a space. */
  private String get(CloseableHttpClient client, String path) throws IOException {
    HttpGet request = new HttpGet(path);
    request.setConfig(TestUtils.REQUEST_TIMEOUT_CONFIG);
    HttpResponse response = client.execute(httpsTarget, request);
    return response.getStatusLine().getStatusCode()
        + " "
        + EntityUtils.toString(response.getEntity());
  }
}
