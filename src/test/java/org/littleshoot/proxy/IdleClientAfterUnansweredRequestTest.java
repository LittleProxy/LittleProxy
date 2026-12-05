package org.littleshoot.proxy;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/**
 * Regression test for #53: after the upstream server failed to answer a request (it closed the
 * connection, so the client got a 502, or it stayed silent, so the client got a 504), the idle
 * keep-alive client connection was never closed. The client had read more recently than the server,
 * and the client's idle timeout only hung up when the server had read at least as recently.
 */
@Tag("slow-test")
final class IdleClientAfterUnansweredRequestTest {

  private static final String UPSTREAM_HOST = "127.0.0.1";
  private static final int IDLE_TIMEOUT_SECONDS = 1;

  /** Long enough for several idle timeouts, short enough not to hang the build on a regression. */
  private static final int CLIENT_READ_TIMEOUT_MILLIS = 8000;

  private final ServerSocket upstream =
      new ServerSocket(0, 50, InetAddress.getByName(UPSTREAM_HOST));
  private final HttpProxyServer proxyServer =
      DefaultHttpProxyServer.bootstrap()
          .withPort(0)
          .withIdleConnectionTimeout(IDLE_TIMEOUT_SECONDS)
          .start();

  /** Keeps the upstream socket open until the test ends, for the cases where it must not close. */
  private final CountDownLatch testFinished = new CountDownLatch(1);

  IdleClientAfterUnansweredRequestTest() throws IOException {}

  @AfterEach
  void tearDown() throws IOException {
    testFinished.countDown();
    proxyServer.abort();
    upstream.close();
  }

  @Test
  void closesIdleClientAfterBadGatewayForServerClose() throws IOException {
    serveOneRequest(null, false);

    try (Socket client = connectToProxy()) {
      assertThat(sendRequestAndReadStatusLine(client)).isEqualTo("HTTP/1.1 502 Bad Gateway");
      assertClosedByProxy(client);
    }
  }

  @Test
  void closesIdleClientAfterGatewayTimeout() throws IOException {
    serveOneRequest(null, true);

    try (Socket client = connectToProxy()) {
      assertThat(sendRequestAndReadStatusLine(client)).isEqualTo("HTTP/1.1 504 Gateway Timeout");
      assertClosedByProxy(client);
    }
  }

  @Test
  void closesIdleClientAfterCompleteResponse() throws IOException {
    serveOneRequest("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok", true);

    try (Socket client = connectToProxy()) {
      assertThat(sendRequestAndReadStatusLine(client)).isEqualTo("HTTP/1.1 200 OK");
      assertClosedByProxy(client);
    }
  }

  /**
   * Accepts one connection, reads the request headers and writes {@code response} (if any). Then
   * keeps the connection open until the test ends if {@code keepOpen}, or closes it.
   */
  private void serveOneRequest(String response, boolean keepOpen) {
    Thread thread =
        new Thread(
            () -> {
              try (Socket socket = upstream.accept()) {
                readHeaders(socket.getInputStream());
                if (response != null) {
                  OutputStream out = socket.getOutputStream();
                  out.write(response.getBytes(US_ASCII));
                  out.flush();
                }
                if (keepOpen) {
                  testFinished.await(30, TimeUnit.SECONDS);
                }
              } catch (IOException | InterruptedException ignored) {
                // the test fails on the client side
              }
            },
            "upstream");
    thread.setDaemon(true);
    thread.start();
  }

  private Socket connectToProxy() throws IOException {
    Socket client = new Socket(UPSTREAM_HOST, proxyServer.getListenAddress().getPort());
    client.setSoTimeout(CLIENT_READ_TIMEOUT_MILLIS);
    return client;
  }

  /** Sends a keep-alive GET to the upstream through the proxy and reads the response status. */
  private String sendRequestAndReadStatusLine(Socket client) throws IOException {
    String target = UPSTREAM_HOST + ":" + upstream.getLocalPort();
    String request = "GET http://" + target + "/ HTTP/1.1\r\nHost: " + target + "\r\n\r\n";
    client.getOutputStream().write(request.getBytes(US_ASCII));
    client.getOutputStream().flush();

    StringBuilder statusLine = new StringBuilder();
    InputStream in = client.getInputStream();
    for (int b = in.read(); b >= 0 && b != '\r'; b = in.read()) {
      statusLine.append((char) b);
    }
    return statusLine.toString();
  }

  /** Reads (and drops) the rest of the response until the proxy closes the idle connection. */
  private static void assertClosedByProxy(Socket client) throws IOException {
    InputStream in = client.getInputStream();
    byte[] buffer = new byte[1024];
    try {
      while (in.read(buffer) >= 0) {
        // drain
      }
    } catch (SocketTimeoutException e) {
      throw new AssertionError(
          "the proxy did not close the idle client connection within "
              + CLIENT_READ_TIMEOUT_MILLIS
              + " ms",
          e);
    }
  }

  private static void readHeaders(InputStream in) throws IOException {
    int matched = 0;
    byte[] end = "\r\n\r\n".getBytes(US_ASCII);
    while (matched < end.length) {
      int b = in.read();
      if (b < 0) {
        return;
      }
      matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
    }
  }
}
