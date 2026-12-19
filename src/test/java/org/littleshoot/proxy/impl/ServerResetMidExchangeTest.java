package org.littleshoot.proxy.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.HttpProxyServer;

/**
 * When the upstream resets the connection while the client's request body is still being streamed,
 * or while the response is only partly sent, the client connection must be closed: the request
 * decoder would otherwise swallow the next request as body bytes, and the next response would be
 * read as the rest of the truncated one.
 */
class ServerResetMidExchangeTest {
  private ServerSocket upstream;
  private HttpProxyServer proxy;

  @AfterEach
  void tearDown() throws IOException {
    if (proxy != null) {
      proxy.abort();
    }
    if (upstream != null) {
      upstream.close();
    }
  }

  @Test
  void incompleteChunkedRequestBodyClosesClientConnectionAfterBadGateway() throws IOException {
    start(ServerResetMidExchangeTest::resetAfterReadingSomeOfRequest);
    try (Socket client = connectClient()) {
      OutputStream out = client.getOutputStream();
      out.write(
          ("POST http://"
                  + target()
                  + "/upload HTTP/1.1\r\nHost: "
                  + target()
                  + "\r\nTransfer-Encoding: chunked\r\n\r\n"
                  + "5\r\nhello\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();

      InputStream in = client.getInputStream();
      assertThat(readResponseHead(in)).startsWith("HTTP/1.1 502");
      // the terminating chunk was never sent, so the connection can't be reused
      assertThat(readToEnd(in)).doesNotContain("HTTP/1.1");
    }
  }

  @Test
  void incompleteContentLengthRequestBodyClosesClientConnectionAfterBadGateway()
      throws IOException {
    start(ServerResetMidExchangeTest::resetAfterReadingSomeOfRequest);
    try (Socket client = connectClient()) {
      OutputStream out = client.getOutputStream();
      out.write(
          ("POST http://"
                  + target()
                  + "/upload HTTP/1.1\r\nHost: "
                  + target()
                  + "\r\nContent-Length: 1000\r\n\r\nhello")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();

      InputStream in = client.getInputStream();
      assertThat(readResponseHead(in)).startsWith("HTTP/1.1 502");
      assertThat(readToEnd(in)).doesNotContain("HTTP/1.1");
    }
  }

  @Test
  void incompleteResponseBodyClosesClientConnection() throws IOException {
    start(ServerResetMidExchangeTest::resetAfterPartialResponse);
    try (Socket client = connectClient()) {
      OutputStream out = client.getOutputStream();
      out.write(
          ("GET http://" + target() + "/ HTTP/1.1\r\nHost: " + target() + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();

      InputStream in = client.getInputStream();
      assertThat(readResponseHead(in)).startsWith("HTTP/1.1 200");
      // 100 bytes were announced but only 10 sent; the proxy must hang up rather than wait
      // (the socket timeout fails the test) and must not append a 502 to the partial body.
      String rest = readToEnd(in);
      assertThat(rest).doesNotContain("502");
      assertThat(rest.length()).isLessThan(100);
    }
  }

  private void start(Consumer<Socket> upstreamBehavior) throws IOException {
    upstream = new ServerSocket(0);
    Thread thread =
        new Thread(
            () -> {
              while (!upstream.isClosed()) {
                try (Socket socket = upstream.accept()) {
                  upstreamBehavior.accept(socket);
                } catch (IOException e) {
                  if (upstream.isClosed()) {
                    return;
                  }
                }
              }
            },
            "reset-upstream");
    thread.setDaemon(true);
    thread.start();
    proxy = DefaultHttpProxyServer.bootstrap().withPort(0).start();
  }

  private String target() {
    return "127.0.0.1:" + upstream.getLocalPort();
  }

  private Socket connectClient() throws IOException {
    Socket client = new Socket();
    client.connect(new InetSocketAddress("127.0.0.1", proxy.getListenAddress().getPort()));
    client.setSoTimeout(15_000);
    return client;
  }

  private static void resetAfterReadingSomeOfRequest(Socket socket) {
    try {
      InputStream in = socket.getInputStream();
      ByteArrayOutputStream seen = new ByteArrayOutputStream();
      byte[] buf = new byte[1024];
      while (!seen.toString(StandardCharsets.US_ASCII).contains("hello")) {
        int n = in.read(buf);
        if (n < 0) {
          return;
        }
        seen.write(buf, 0, n);
      }
      socket.setSoLinger(true, 0);
    } catch (IOException ignored) {
      // the socket is being torn down anyway
    }
  }

  private static void resetAfterPartialResponse(Socket socket) {
    try {
      InputStream in = socket.getInputStream();
      ByteArrayOutputStream seen = new ByteArrayOutputStream();
      byte[] buf = new byte[1024];
      while (!seen.toString(StandardCharsets.US_ASCII).contains("\r\n\r\n")) {
        int n = in.read(buf);
        if (n < 0) {
          return;
        }
        seen.write(buf, 0, n);
      }
      OutputStream out = socket.getOutputStream();
      out.write(
          "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n0123456789"
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      // let the proxy forward the partial response before the reset
      Thread.sleep(200);
      socket.setSoLinger(true, 0);
    } catch (IOException ignored) {
      // the socket is being torn down anyway
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Reads the status line and headers plus any Content-Length body; returns the status line. */
  private static String readResponseHead(InputStream in) throws IOException {
    String statusLine = readLine(in);
    int contentLength = 0;
    for (String header = readLine(in); !header.isEmpty(); header = readLine(in)) {
      if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
        contentLength = Integer.parseInt(header.substring("content-length:".length()).trim());
      }
    }
    if (!statusLine.startsWith("HTTP/1.1 200")) {
      for (int i = 0; i < contentLength; i++) {
        if (in.read() < 0) {
          break;
        }
      }
    }
    return statusLine;
  }

  /** Reads until the peer closes the connection; a timeout means it stayed open. */
  private static String readToEnd(InputStream in) throws IOException {
    ByteArrayOutputStream rest = new ByteArrayOutputStream();
    try {
      for (int b = in.read(); b >= 0; b = in.read()) {
        rest.write(b);
      }
    } catch (IOException e) {
      // a reset after the data was delivered also means the connection is closed
      if (e instanceof java.net.SocketTimeoutException) {
        throw e;
      }
    }
    return rest.toString(StandardCharsets.US_ASCII);
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    for (int b = in.read(); b != '\n'; b = in.read()) {
      if (b < 0) {
        throw new IOException("Connection closed before a complete line");
      }
      if (b != '\r') {
        line.write(b);
      }
    }
    return line.toString(StandardCharsets.US_ASCII);
  }
}
