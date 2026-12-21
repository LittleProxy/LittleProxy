package org.littleshoot.proxy.impl;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.littleshoot.proxy.HttpProxyServer;

/**
 * Deterministic check that the client side of a WebSocket upgrade stops parsing HTTP
 * <em>before</em> the 101 Switching Protocols response is written, not after.
 *
 * <p>A client may send its first frame as soon as it sees the 101. {@link
 * ClientToProxyConnection#upgradeCleanupDelayMillis} holds the proxy in the state where the 101 is
 * written but its follow-up work has not run, so the frame is guaranteed to arrive in that window.
 * If the HTTP decoder were still installed then, it would answer the frame with 400 Bad Request.
 */
@Isolated // the hook is static
final class WebSocketUpgradeOrderingTest {
  /** A masked text frame, as a client sends it: "Hello" with the mask 0a0a0a0a. */
  private static final byte[] FRAME = {
    (byte) 0x81, (byte) 0x85, 0x0a, 0x0a, 0x0a, 0x0a, 0x42, 0x6f, 0x66, 0x66, 0x65
  };

  private final ExecutorService originThreads = Executors.newCachedThreadPool();
  private final CompletableFuture<byte[]> frameReceivedByOrigin = new CompletableFuture<>();
  private HttpProxyServer proxy;
  private ServerSocket origin;

  @AfterEach
  void tearDown() throws IOException {
    ClientToProxyConnection.upgradeCleanupDelayMillis = 0;
    if (proxy != null) {
      proxy.abort();
    }
    if (origin != null) {
      origin.close();
    }
    originThreads.shutdownNow();
  }

  @Test
  @Timeout(20)
  void firstFrameIsForwardedWhileTheUpgradeFollowUpIsStillPending() throws Exception {
    ClientToProxyConnection.upgradeCleanupDelayMillis = 1000;
    origin = new ServerSocket(0);
    originThreads.submit(this::serveOnce);
    proxy = DefaultHttpProxyServer.bootstrap().withPort(0).start();
    final String target = "127.0.0.1:" + origin.getLocalPort();

    try (Socket socket =
        new Socket(proxy.getListenAddress().getHostString(), proxy.getListenAddress().getPort())) {
      socket.setSoTimeout(10000);
      final OutputStream out = socket.getOutputStream();
      out.write(
          ("GET http://"
                  + target
                  + "/websocket HTTP/1.1\r\n"
                  + "Host: "
                  + target
                  + "\r\n"
                  + "Upgrade: websocket\r\n"
                  + "Connection: Upgrade\r\n"
                  + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                  + "Sec-WebSocket-Version: 13\r\n"
                  + "\r\n")
              .getBytes(US_ASCII));
      out.flush();

      final InputStream in = socket.getInputStream();
      assertThat(readUntilEndOfHeaders(in)).startsWith("HTTP/1.1 101");

      out.write(FRAME);
      out.flush();

      assertThat(frameReceivedByOrigin.get(10, TimeUnit.SECONDS)).isEqualTo(FRAME);
    }
  }

  /** Completes the WebSocket handshake, then records the first frame it receives. */
  private void serveOnce() {
    try (Socket socket = origin.accept()) {
      socket.setSoTimeout(10000);
      final InputStream in = socket.getInputStream();
      final OutputStream out = socket.getOutputStream();
      readUntilEndOfHeaders(in);
      out.write(
          ("HTTP/1.1 101 Switching Protocols\r\n"
                  + "Upgrade: websocket\r\n"
                  + "Connection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n"
                  + "\r\n")
              .getBytes(US_ASCII));
      out.flush();
      frameReceivedByOrigin.complete(in.readNBytes(FRAME.length));
    } catch (IOException e) {
      frameReceivedByOrigin.completeExceptionally(e);
    }
  }

  private static String readUntilEndOfHeaders(final InputStream in) throws IOException {
    final ByteArrayOutputStream headers = new ByteArrayOutputStream();
    while (!headers.toString(US_ASCII).endsWith("\r\n\r\n")) {
      final int b = in.read();
      if (b < 0) {
        break;
      }
      headers.write(b);
    }
    return headers.toString(US_ASCII);
  }
}
