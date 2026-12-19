package org.littleshoot.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.codec.http.HttpRequest;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.http.HttpHost;
import org.apache.http.HttpResponse;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/** The request-aware {@link ProxyAuthenticator#authenticate(String, String, HttpRequest)}. */
final class RequestAwareProxyAuthenticatorTest {

  private final CopyOnWriteArrayList<String> seenUris = new CopyOnWriteArrayList<>();
  private Server webServer;
  private HttpProxyServer proxyServer;

  @BeforeEach
  void setUp() {
    webServer = TestUtils.startWebServer();
    proxyServer =
        DefaultHttpProxyServer.bootstrap()
            .withPort(0)
            .withProxyAuthenticator(
                new ProxyAuthenticator() {
                  @Override
                  public boolean authenticate(String userName, String password) {
                    throw new AssertionError("request-aware overload must be used");
                  }

                  @Override
                  public boolean authenticate(
                      String userName, String password, HttpRequest request) {
                    seenUris.add(request.uri());
                    return "user".equals(userName)
                        && "pass".equals(password)
                        && !request.uri().contains("/forbidden");
                  }

                  @Override
                  public String getRealm() {
                    return null;
                  }
                })
            .start();
  }

  @AfterEach
  void tearDown() throws Exception {
    proxyServer.abort();
    webServer.stop();
  }

  @Test
  void authenticatorReceivesTheRequest() throws Exception {
    try (CloseableHttpClient client = clientWithCredentials()) {
      HttpResponse response =
          client.execute(
              new HttpGet("http://127.0.0.1:" + TestUtils.findLocalHttpPort(webServer) + "/"));
      EntityUtils.consume(response.getEntity());
      assertThat(response.getStatusLine().getStatusCode()).isEqualTo(200);
    }
    assertThat(seenUris)
        .singleElement()
        .isEqualTo("http://127.0.0.1:" + TestUtils.findLocalHttpPort(webServer) + "/");
  }

  @Test
  void authenticatorCanDenyBasedOnTheRequest() throws Exception {
    try (CloseableHttpClient client = clientWithCredentials()) {
      HttpResponse response =
          client.execute(
              new HttpGet(
                  "http://127.0.0.1:" + TestUtils.findLocalHttpPort(webServer) + "/forbidden"));
      EntityUtils.consume(response.getEntity());
      assertThat(response.getStatusLine().getStatusCode()).isEqualTo(407);
    }
    assertThat(seenUris).isNotEmpty().allMatch(uri -> uri.endsWith("/forbidden"));
  }

  private CloseableHttpClient clientWithCredentials() {
    int proxyPort = proxyServer.getListenAddress().getPort();
    CredentialsProvider credentials = new BasicCredentialsProvider();
    credentials.setCredentials(
        new AuthScope("127.0.0.1", proxyPort), new UsernamePasswordCredentials("user", "pass"));
    return HttpClients.custom()
        .setDefaultCredentialsProvider(credentials)
        .setProxy(new HttpHost("127.0.0.1", proxyPort))
        .build();
  }
}
