package org.littleshoot.proxy.websockets;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.littleshoot.proxy.HttpProxyServer;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;

/**
 * A WebSocket client may send its first frame the moment it receives the 101 Switching Protocols
 * response. The proxy must already have stopped parsing HTTP by then, or it answers the frame with
 * 400 Bad Request and closes the connection.
 *
 * <p>The window is only microseconds wide, so this test repeats the handshake many times.
 */
@Tag("slow-test")
final class WebSocketFirstFrameTest {
  private static final int ATTEMPTS = 200;

  /** A masked text frame, as a client sends it: "Hello" with the mask 0a0a0a0a. */
  private static final byte[] FRAME = {
    (byte) 0x81, (byte) 0x85, 0x0a, 0x0a, 0x0a, 0x0a, 0x42, 0x6f, 0x66, 0x66, 0x65
  };

  private final ExecutorService originThreads = Executors.newCachedThreadPool();
  private HttpProxyServer proxy;
  private ServerSocket origin;

  @AfterEach
  void tearDown() throws IOException {
    if (proxy != null) {
      proxy.abort();
    }
    if (origin != null) {
      origin.close();
    }
    originThreads.shutdownNow();
  }

  @Test
  @Timeout(120)
  void firstFrameSentRightAfterTheHandshakeResponseIsForwarded() throws Exception {
    origin = new ServerSocket(0);
    originThreads.submit(this::acceptLoop);
    proxy = DefaultHttpProxyServer.bootstrap().withPort(0).start();
    final InetSocketAddress proxyAddress = proxy.getListenAddress();
    final String target = "127.0.0.1:" + origin.getLocalPort();

    for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
      try (Socket socket = new Socket(proxyAddress.getHostString(), proxyAddress.getPort())) {
        socket.setSoTimeout(5000);
        socket.setTcpNoDelay(true);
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
        assertThat(readUntilEndOfHeaders(in))
            .as("handshake response, attempt %s", attempt)
            .startsWith("HTTP/1.1 101");

        // straight away, as a real client does
        out.write(FRAME);
        out.flush();

        assertThat(in.readNBytes(FRAME.length))
            .as("echo of the first frame, attempt %s", attempt)
            .isEqualTo(FRAME);
      }
    }
  }

  private void acceptLoop() {
    while (!origin.isClosed()) {
      try {
        final Socket socket = origin.accept();
        originThreads.submit(() -> serve(socket));
      } catch (IOException e) {
        return;
      }
    }
  }

  /** Completes the WebSocket handshake, then echoes whatever the client sends. */
  private static void serve(final Socket socket) {
    try (socket) {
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
      final byte[] frame = in.readNBytes(FRAME.length);
      out.write(frame);
      out.flush();
      // keep the connection open until the client has read the echo and left
      in.read();
    } catch (IOException ignored) {
      // client is gone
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
