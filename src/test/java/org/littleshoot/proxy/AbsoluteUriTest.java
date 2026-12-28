package org.littleshoot.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.codec.http.HttpRequest;
import java.io.IOException;
import java.net.Socket;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.test.SocketClientUtil;

/**
 * Tests requests for absolute URIs that HTTP clients normalize, so they are written to a raw
 * socket.
 */
public final class AbsoluteUriTest extends AbstractProxyTest {
  private final Queue<String> urisSentToServer = new ConcurrentLinkedQueue<>();

  @Override
  protected void setUp() {
    proxyServer =
        bootstrapProxy()
            .withPort(0)
            .plusActivityTracker(
                new ActivityTrackerAdapter() {
                  @Override
                  public void requestSentToServer(
                      FullFlowContext flowContext, HttpRequest httpRequest) {
                    urisSentToServer.add(httpRequest.uri());
                  }
                })
            .start();
  }

  @Test
  public void testQueryWithoutPath() throws IOException {
    assertThat(get("http://" + webHost.toHostString() + "?lang=vi")).startsWith("HTTP/1.1 200");
    assertThat(urisSentToServer).containsExactly("/?lang=vi");
  }

  @Test
  public void testUserInfo() throws IOException {
    assertThat(get("http://user:pass@" + webHost.toHostString() + "/p")).startsWith("HTTP/1.1 200");
    assertThat(urisSentToServer).containsExactly("/p");
  }

  @Test
  public void testFragmentWithoutPath() throws IOException {
    assertThat(get("http://" + webHost.toHostString() + "#x")).startsWith("HTTP/1.1 200");
    assertThat(urisSentToServer).containsExactly("/");
  }

  private String get(String uri) throws IOException {
    try (Socket socket = SocketClientUtil.getSocketToProxyServer(proxyServer)) {
      SocketClientUtil.writeStringToSocket(
          "GET "
              + uri
              + " HTTP/1.1\r\nHost: "
              + webHost.toHostString()
              + "\r\nConnection: close\r\n\r\n",
          socket);
      return SocketClientUtil.readStringFromSocket(socket);
    }
  }
}
