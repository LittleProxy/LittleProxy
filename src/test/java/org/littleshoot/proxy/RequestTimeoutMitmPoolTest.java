package org.littleshoot.proxy;

import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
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
import org.littleshoot.proxy.impl.ServerConnectionPool;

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

  /** The filters answer requests to this path themselves, after the proxy picked a connection. */
  private static final String SHORT_CIRCUIT_PATH = "/short-circuit";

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
                    public io.netty.handler.codec.http.@Nullable HttpResponse proxyToServerRequest(
                        HttpObject httpObject) {
                      if (!originalRequest.uri().endsWith(SHORT_CIRCUIT_PATH)) {
                        return null;
                      }
                      DefaultFullHttpResponse response = new DefaultFullHttpResponse(HTTP_1_1, OK);
                      HttpUtil.setContentLength(response, 0);
                      return response;
                    }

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

  /**
   * A request the filters answered themselves must not release the client's connection to the pool
   * either: another client could borrow it while this one still uses it, and they would both decide
   * what to do with it when they disconnect.
   */
  @Test
  void keepsConnectionOfShortCircuitedRequestWithItsClient() throws Exception {
    ServerConnectionPool pool =
        requireNonNull(((DefaultHttpProxyServer) proxyServer).getServerConnectionPool());
    try (CloseableHttpClient client = newClient()) {
      assertThat(get(client, SHORT_CIRCUIT_PATH)).isEqualTo("200 ");
      assertThat(pool.getMetrics().getIdleConnections())
          .as("the connection must stay with its client, not wait in the pool")
          .isZero();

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
