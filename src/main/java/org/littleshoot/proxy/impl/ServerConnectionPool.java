package org.littleshoot.proxy.impl;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.traffic.GlobalTrafficShapingHandler;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.HttpFilters;
import org.littleshoot.proxy.HttpProxyServer;

/**
 * Interface for pooling ProxyToServerConnection instances.
 *
 * <p>Implementations are discovered at startup through the Java {@link java.util.ServiceLoader}:
 * each implementation is registered in {@code
 * META-INF/services/org.littleshoot.proxy.impl.ServerConnectionPool} and provides a public
 * no-argument constructor. The chosen implementation is selected by name via {@link #getName()} and
 * configured once through {@link #initialize(HttpProxyServer, GlobalTrafficShapingHandler, Map)}.
 *
 * <ul>
 *   <li>{@link ConcurrentMapServerConnectionPool} - Simple ConcurrentHashMap-based pool
 * </ul>
 */
public interface ServerConnectionPool extends NamedService {

  /** Name of the built-in {@link ConcurrentMapServerConnectionPool} implementation. */
  String DEFAULT_NAME = "concurrent_map";

  /** Standard option key: maximum number of connections per host:port ({@link Integer}). */
  String OPTION_MAX_CONNECTIONS_PER_HOST = "maxConnectionsPerHost";

  /** Standard option key: maximum total number of connections ({@link Integer}). */
  String OPTION_MAX_CONNECTIONS = "maxTotalConnections";

  /**
   * Standard option key: idle timeout before a pooled connection is evicted, as a {@link Duration}
   * or absent when eviction is disabled.
   */
  String OPTION_IDLE_TIMEOUT = "poolIdleTimeout";

  /**
   * Initializes this pool with the dependencies and options it needs. The server calls it at most
   * once per instance; implementations must throw {@link IllegalStateException} if it is invoked
   * again after a successful initialization.
   *
   * <p>The option map carries the standard keys documented on this interface plus any
   * implementation-specific keys supplied through the bootstrap. Values may be typed objects or raw
   * {@link String}s from a properties file; normalize them with {@link PoolConfigUtils}.
   *
   * <p>If this method throws, the server discards this instance and resolves a fresh one on the
   * next request, so a failed initialization must not leave any threads, executors, or connections
   * running.
   *
   * @param server the proxy server this pool serves
   * @param globalTrafficShapingHandler the server's traffic shaping handler, or null when
   *     throttling is disabled
   * @param options read-only map of options for the pool implementation
   */
  void initialize(
      HttpProxyServer server,
      @Nullable GlobalTrafficShapingHandler globalTrafficShapingHandler,
      Map<String, Object> options);

  /**
   * Gets a connection for the given host and port, or creates one if it doesn't exist.
   *
   * @param serverHostAndPort the server host and port key
   * @param chainedProxyAddress the address of the resolved chained proxy, used to segregate
   *     connections by upstream route (null for direct connections)
   * @param clientConnection the client connection that needs the server connection
   * @param initialFilters the initial HTTP filters
   * @param initialHttpRequest the initial HTTP request
   * @return the ProxyToServerConnection, or null if creation failed or pool is exhausted
   */
  @Nullable ProxyToServerConnection getOrCreateConnection(
      String serverHostAndPort,
      @Nullable InetSocketAddress chainedProxyAddress,
      ClientToProxyConnection clientConnection,
      HttpFilters initialFilters,
      HttpRequest initialHttpRequest);

  /**
   * Releases a connection back to the pool after a request is complete.
   *
   * @param connection the connection to release
   */
  void releaseConnection(ProxyToServerConnection connection);

  /**
   * Registers a pending request for HTTP pipelining support.
   *
   * @param channel the server channel
   * @param clientConnection the client connection that made the request
   * @param request the HTTP request
   * @param filters the filters active for this request
   */
  void registerPendingRequest(
      Channel channel,
      ClientToProxyConnection clientConnection,
      HttpRequest request,
      HttpFilters filters);

  /**
   * Like {@link #registerPendingRequest(Channel, ClientToProxyConnection, HttpRequest,
   * HttpFilters)}, also remembering the request's identifier so the response can be reported to
   * {@link org.littleshoot.proxy.ActivityTracker}s with it. The default implementation drops the
   * identifier.
   *
   * @param requestId the request identifier, or null when no tracker is registered
   */
  default void registerPendingRequest(
      Channel channel,
      ClientToProxyConnection clientConnection,
      HttpRequest request,
      HttpFilters filters,
      @Nullable String requestId) {
    registerPendingRequest(channel, clientConnection, request, filters);
  }

  /**
   * Gets and removes the oldest pending request for the given channel (FIFO order for pipelining).
   *
   * @param channel the server channel
   * @return the oldest pending request, or null if none found
   */
  @Nullable PendingRequest removePendingRequest(Channel channel);

  /**
   * Gets the oldest pending request without removing it.
   *
   * @param channel the server channel
   * @return the oldest pending request, or null if none found
   */
  @Nullable PendingRequest peekPendingRequest(Channel channel);

  /**
   * Drains and removes all pending requests for the given channel.
   *
   * @param channel the server channel
   */
  void drainPendingRequests(Channel channel);

  /**
   * Removes a connection from the pool when it's disconnected.
   *
   * @param connection the connection being removed
   */
  void removeConnection(ProxyToServerConnection connection);

  /** Closes all connections in the pool. */
  void closeAll();

  /** Returns the maximum number of connections allowed per host. */
  int getMaxConnectionsPerHost();

  /** Returns the maximum total number of connections allowed in the pool. */
  int getMaxConnections();

  /**
   * Sets the idle timeout for connections. Connections idle for longer than this duration will be
   * evicted.
   *
   * @param idleTimeout the idle timeout duration, or null to disable
   */
  void setIdleTimeout(@Nullable Duration idleTimeout);

  /** Returns the configured idle timeout, or null if not set. */
  @Nullable Duration getIdleTimeout();

  /**
   * Enables or disables connection validation. When enabled, connections are validated before being
   * borrowed from the pool to ensure they are still functional.
   *
   * @param validationEnabled true to enable validation, false to disable
   */
  void setConnectionValidationEnabled(boolean validationEnabled);

  /** Returns true if connection validation is enabled. */
  boolean isConnectionValidationEnabled();

  /**
   * Returns current pool metrics.
   *
   * @return PoolMetrics with current statistics
   */
  PoolMetrics getMetrics();

  default String computePoolKey(
      String serverHostAndPort, @Nullable InetSocketAddress chainedProxyAddress) {
    if (chainedProxyAddress == null) {
      return serverHostAndPort + ":direct";
    }
    if (chainedProxyAddress.getAddress() == null) {
      // Unresolved address - use hostname string instead
      return serverHostAndPort
          + ":"
          + chainedProxyAddress.getHostString()
          + ":"
          + chainedProxyAddress.getPort();
    }
    return serverHostAndPort
        + ":"
        + chainedProxyAddress.getAddress().getHostAddress()
        + ":"
        + chainedProxyAddress.getPort();
  }
}
