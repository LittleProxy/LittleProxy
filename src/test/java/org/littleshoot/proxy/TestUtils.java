package org.littleshoot.proxy;

import static org.assertj.core.api.Assumptions.assumeThat;

import com.sun.management.UnixOperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.TrustSelfSignedStrategy;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.ssl.SSLContextBuilder;
import org.eclipse.jetty.server.*;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.littleshoot.proxy.extras.SelfSignedSslEngineSource;
import org.littleshoot.proxy.impl.DefaultHttpProxyServer;
import org.littleshoot.proxy.impl.ServerConnectionPool;

public class TestUtils {

  /**
   * Fails a request whose response stalls instead of letting it hang until the CI step times out.
   * The socket timeout limits the time between two packets, not the whole request.
   */
  public static final RequestConfig REQUEST_TIMEOUT_CONFIG =
      RequestConfig.custom().setConnectTimeout(5000).setSocketTimeout(30_000).build();

  private static final String LOOPBACK = "127.0.0.1";

  /**
   * Waits until the server connection pool of {@code proxy} holds no connection. A pooled
   * connection leaves the pool only once its channel is inactive, on the connection's event loop,
   * which can be a little after the client saw the proxy's response.
   */
  public static void awaitEmptyConnectionPool(HttpProxyServer proxy) throws InterruptedException {
    ServerConnectionPool pool =
        Objects.requireNonNull(((DefaultHttpProxyServer) proxy).getServerConnectionPool());
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (pool.getMetrics().getTotalConnections() > 0) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("the pool still holds connections: " + pool.getMetrics());
      }
      Thread.sleep(10);
    }
  }

  private TestUtils() {}

  /**
   * Creates and starts an embedded web server on a JVM-assigned HTTP ports. Each response has a
   * body that indicates how many bytes were received with a message like "Received x bytes\n".
   *
   * @return Instance of Server
   */
  public static Server startWebServer() {
    return startWebServer(false, "target/littleproxy_keystore.jks");
  }

  /**
   * Creates and starts an embedded web server on a JVM-assigned HTTP ports. Creates and starts
   * embedded web server that is running on given port. Each response has a body that contains the
   * specified contents.
   *
   * @return Instance of Server
   */
  public static Server startWebServerWithResponse(byte[] content) {
    return startWebServerWithResponse(false, content);
  }

  /**
   * Creates and starts an embedded web server on JVM-assigned HTTP and HTTPS ports. Each response
   * has a body that indicates how many bytes were received with a message like "Received x
   * bytes\n".
   *
   * @param enableHttps if true, an HTTPS connector will be added to the web server
   * @param keyStorePath path to the keystore file for HTTPS
   * @return Instance of Server
   */
  public static Server startWebServer(boolean enableHttps, String keyStorePath) {
    return startWebServer(enableHttps, keyStorePath, new ReadRequestBodyHandler(null));
  }

  /**
   * Same as {@link #startWebServer(boolean, String)}, but requests are handled by the given
   * handler.
   */
  public static Server startWebServer(boolean enableHttps, String keyStorePath, Handler handler) {
    final Server httpServer = newLoopbackServer();
    httpServer.setHandler(handler);

    if (enableHttps) {
      // Add SSL connector
      SelfSignedSslEngineSource contextSource = new SelfSignedSslEngineSource(keyStorePath);
      ServerConnector connector = createServerConnector(contextSource, httpServer);
      connector.setHost(LOOPBACK);
      connector.setPort(0);
      connector.setIdleTimeout(0);
      httpServer.addConnector(connector);
    }

    try {
      httpServer.start();
    } catch (Exception e) {
      throw new RuntimeException("Error starting Jetty web server", e);
    }

    return httpServer;
  }

  /**
   * Binding to the wildcard address lets the OS hand out a port that another process (e.g. the
   * IntelliJ built-in server) already listens on at 127.0.0.1 — macOS allows both binds, and
   * connections to 127.0.0.1 then reach the other process instead of Jetty.
   */
  private static Server newLoopbackServer() {
    Server server = new Server();
    ServerConnector connector = new ServerConnector(server);
    connector.setHost(LOOPBACK);
    connector.setPort(0);
    server.addConnector(connector);
    return server;
  }

  private static ServerConnector createServerConnector(
      SelfSignedSslEngineSource contextSource, Server httpServer) {
    SSLContext sslContext = contextSource.getSslContext();

    SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();
    sslContextFactory.setSslContext(sslContext);

    SecureRequestCustomizer secureRequestCustomizer = new SecureRequestCustomizer();
    secureRequestCustomizer.setSniHostCheck(false);

    HttpConfiguration httpConfiguration = new HttpConfiguration();
    httpConfiguration.addCustomizer(secureRequestCustomizer);

    HttpConnectionFactory httpConnectionFactory = new HttpConnectionFactory(httpConfiguration);
    return new ServerConnector(httpServer, sslContextFactory, httpConnectionFactory);
  }

  /**
   * Creates and starts an embedded web server on JVM-assigned HTTP and HTTPS ports. Each response
   * has a body that contains the specified contents.
   *
   * @param enableHttps if true, an HTTPS connector will be added to the web server
   * @param content The response the server will return
   * @return Instance of Server
   */
  public static Server startWebServerWithResponse(boolean enableHttps, final byte[] content) {
    final Server httpServer = newLoopbackServer();
    httpServer.setHandler(new ReadRequestBodyHandler(content));

    if (enableHttps) {
      // Add SSL connector
      SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();

      SelfSignedSslEngineSource contextSource =
          new SelfSignedSslEngineSource("target/littleproxy_keystore.jks");
      SSLContext sslContext = contextSource.getSslContext();

      sslContextFactory.setSslContext(sslContext);
      ServerConnector connector = new ServerConnector(httpServer, sslContextFactory);
      connector.setHost(LOOPBACK);
      connector.setPort(0);
      connector.setIdleTimeout(0);
      httpServer.addConnector(connector);
    }

    try {
      httpServer.start();
    } catch (Exception e) {
      throw new RuntimeException("Error starting Jetty web server", e);
    }

    return httpServer;
  }

  /**
   * Finds the port the specified server is listening for HTTP connections on.
   *
   * @param webServer started web server
   * @return HTTP port, or -1 if no HTTP port was found
   */
  public static int findLocalHttpPort(Server webServer) {
    for (Connector connector : webServer.getConnectors()) {
      if (!Objects.equals(connector.getDefaultConnectionFactory().getProtocol(), "SSL")) {
        return ((ServerConnector) connector).getLocalPort();
      }
    }

    return -1;
  }

  /**
   * Finds the port the specified server is listening for HTTPS connections on.
   *
   * @param webServer started web server
   * @return HTTP port, or -1 if no HTTPS port was found
   */
  public static int findLocalHttpsPort(Server webServer) {
    for (Connector connector : webServer.getConnectors()) {
      if (Objects.equals(connector.getDefaultConnectionFactory().getProtocol(), "SSL")) {
        return ((ServerConnector) connector).getLocalPort();
      }
    }

    return -1;
  }

  /**
   * Creates instance HttpClient that is configured to use proxy server. The proxy server should run
   * on 127.0.0.1 and given port
   *
   * @param port the proxy port
   * @return instance of HttpClient
   */
  public static CloseableHttpClient createProxiedHttpClient(final int port) {
    return buildHttpClient(true, false, port, null, null);
  }

  public static int randomPort() {
    final SecureRandom secureRandom = new SecureRandom();
    for (int i = 0; i < 20; i++) {
      // The +1 on the random int is because
      // Math.abs(Integer.MIN_VALUE) == Integer.MIN_VALUE -- caught
      // by FindBugs.
      final int randomPort = 1024 + (Math.abs(secureRandom.nextInt() + 1) % 60000);
      try (ServerSocket sock = new ServerSocket()) {
        sock.bind(new InetSocketAddress("127.0.0.1", randomPort));
        return sock.getLocalPort();
      } catch (final IOException ignored) {
      }
    }

    // If we can't grab one of our securely chosen random ports, use
    // whatever port the OS assigns.
    try (ServerSocket sock = new ServerSocket()) {
      sock.bind(null);
      return sock.getLocalPort();
    } catch (final IOException e) {
      return 1024 + (Math.abs(secureRandom.nextInt() + 1) % 60000);
    }
  }

  public static long getOpenFileDescriptorsAndPrintMemoryUsage() {
    // Below courtesy of:
    // http://stackoverflow.com/questions/10999076/programmatically-print-the-heap-usage-that-is-typically-printed-on-jvm-exit-when
    MemoryUsage mu = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    MemoryUsage muNH = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
    System.out.println(
        "Init :"
            + mu.getInit()
            + "\nMax :"
            + mu.getMax()
            + "\nUsed :"
            + mu.getUsed()
            + "\nCommitted :"
            + mu.getCommitted()
            + "\nInit NH :"
            + muNH.getInit()
            + "\nMax NH :"
            + muNH.getMax()
            + "\nUsed NH:"
            + muNH.getUsed()
            + "\nCommitted NH:"
            + muNH.getCommitted());

    OperatingSystemMXBean osMxBean = ManagementFactory.getOperatingSystemMXBean();

    if (osMxBean instanceof UnixOperatingSystemMXBean unixOsMxBean) {
      return unixOsMxBean.getOpenFileDescriptorCount();
    } else {
      throw new UnsupportedOperationException(
          "Unable to determine number of open file handles on non-Unix system");
    }
  }

  /**
   * Determines if we are running on a Unix-like operating system that exposes a {@link
   * com.sun.management.UnixOperatingSystemMXBean}.
   *
   * @return true if this is a Unix OS and the JVM exposes a {@link
   *     com.sun.management.UnixOperatingSystemMXBean}, otherwise false.
   */
  public static boolean isUnixManagementCapable() {
    OperatingSystemMXBean osMxBean = ManagementFactory.getOperatingSystemMXBean();

    return (osMxBean instanceof UnixOperatingSystemMXBean);
  }

  public static void requireUnix() {
    assumeThat(isUnixManagementCapable()).as("Skipping test on non-Unix OS").isTrue();
  }

  public static void disableOnMac() {
    assumeThat(System.getProperty("os.name"))
        .as("Skipping test on Mac OS")
        .doesNotContainIgnoringCase("mac");
  }

  /**
   * Creates a DefaultHttpClient instance.
   *
   * @return instance of ClosableHttpClient
   */
  public static CloseableHttpClient buildHttpClient(
      boolean isProxied, boolean supportSsl, int proxyPort, String username, String password) {

    HttpClientBuilder builder = HttpClientBuilder.create().setSSLContext(createSslContext());

    if (supportSsl) {
      builder.setSSLHostnameVerifier(new NoopHostnameVerifier());
    }

    if (isProxied) {
      HttpHost proxy = new HttpHost("127.0.0.1", proxyPort);
      builder.setProxy(proxy);
      if (username != null && password != null) {
        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(
            new AuthScope("127.0.0.1", proxyPort),
            new UsernamePasswordCredentials(username, password));
        builder.setDefaultCredentialsProvider(credentialsProvider);
      }
    }

    return builder.build();
  }

  private static SSLContext createSslContext() {
    try {
      return SSLContextBuilder.create().loadTrustMaterial(new TrustSelfSignedStrategy()).build();
    } catch (NoSuchAlgorithmException | KeyManagementException | KeyStoreException e) {
      throw new RuntimeException(e);
    }
  }
}
