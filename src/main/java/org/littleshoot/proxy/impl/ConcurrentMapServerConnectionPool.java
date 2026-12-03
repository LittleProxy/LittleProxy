package org.littleshoot.proxy.impl;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.traffic.GlobalTrafficShapingHandler;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.ChainedProxy;
import org.littleshoot.proxy.ChainedProxyManager;
import org.littleshoot.proxy.HttpFilters;
import org.littleshoot.proxy.HttpProxyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ConcurrentMapServerConnectionPool implements ServerConnectionPool {
  private static final Logger LOG =
      LoggerFactory.getLogger(ConcurrentMapServerConnectionPool.class);

  static final int DEFAULT_MAX_CONNECTIONS_PER_HOST = 10;
  static final int DEFAULT_MAX_TOTAL_CONNECTIONS = 200;

  private final ConcurrentMap<String, ConcurrentMap<ProxyToServerConnection, Boolean>>
      connectionsByHostAndPort = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, Queue<PooledConnection>> availableConnectionsByHostAndPort =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<String, AtomicInteger> connectionCountByHostAndPort =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<Channel, Queue<PendingRequest>> pendingRequestsByChannel =
      new ConcurrentHashMap<>();
  private final AtomicInteger totalConnectionsCreated = new AtomicInteger(0);

  @Nullable private volatile Duration idleTimeout;
  private volatile boolean connectionValidationEnabled = false;
  private final ScheduledExecutorService evictionScheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "connection-pool-eviction");
            t.setDaemon(true);
            return t;
          });
  @Nullable private volatile ScheduledFuture<?> evictionTask;

  private int maxConnectionsPerHost;
  private int maxConnections;
  private DefaultHttpProxyServer proxyServer;
  private GlobalTrafficShapingHandler globalTrafficShapingHandler;

  private final AtomicBoolean initialized = new AtomicBoolean(false);

  private final ConcurrentMap<ProxyToServerConnection, String> connectionKeys =
      new ConcurrentHashMap<>();

  private final java.util.concurrent.atomic.AtomicLong borrowCount =
      new java.util.concurrent.atomic.AtomicLong(0);
  private final java.util.concurrent.atomic.AtomicLong returnCount =
      new java.util.concurrent.atomic.AtomicLong(0);
  private final java.util.concurrent.atomic.AtomicLong evictionCount =
      new java.util.concurrent.atomic.AtomicLong(0);
  private final java.util.concurrent.atomic.AtomicLong validationFailureCount =
      new java.util.concurrent.atomic.AtomicLong(0);

  @Override
  public String getName() {
    return ServerConnectionPool.DEFAULT_NAME;
  }

  @Override
  public void initialize(
      HttpProxyServer server,
      @Nullable GlobalTrafficShapingHandler globalTrafficShapingHandler,
      Map<String, Object> options) {
    java.util.Objects.requireNonNull(server, "server must not be null");
    java.util.Objects.requireNonNull(options, "options must not be null");
    // Report a repeated initialize as "already initialized" before validating options, so the
    // one-shot contract holds even when the second call also carries a bad option. The
    // compareAndSet further down still guards against concurrent first-time callers.
    if (initialized.get()) {
      throw new IllegalStateException("Server connection pool already initialized: " + getName());
    }
    if (!(server instanceof DefaultHttpProxyServer)) {
      throw new IllegalStateException(
          "DefaultHttpProxyServer expected but got: " + server.getClass().getName());
    }

    // Parse and validate every option before taking the one-shot initialization guard, so a
    // rejected option leaves this instance untouched and re-initializable.
    int maxConnPerHost =
        PoolConfigUtils.intValue(
            ServerConnectionPool.OPTION_MAX_CONNECTIONS_PER_HOST,
            options.getOrDefault(
                ServerConnectionPool.OPTION_MAX_CONNECTIONS_PER_HOST,
                DEFAULT_MAX_CONNECTIONS_PER_HOST));
    int maxConn =
        PoolConfigUtils.intValue(
            ServerConnectionPool.OPTION_MAX_CONNECTIONS,
            options.getOrDefault(
                ServerConnectionPool.OPTION_MAX_CONNECTIONS, DEFAULT_MAX_TOTAL_CONNECTIONS));
    Object idleTimeoutOption = options.get(ServerConnectionPool.OPTION_IDLE_TIMEOUT);
    @Nullable Duration parsedIdleTimeout =
        idleTimeoutOption != null
            ? PoolConfigUtils.durationValue(
                ServerConnectionPool.OPTION_IDLE_TIMEOUT, idleTimeoutOption)
            : null;

    if (!initialized.compareAndSet(false, true)) {
      throw new IllegalStateException("Server connection pool already initialized: " + getName());
    }

    try {
      this.proxyServer = (DefaultHttpProxyServer) server;
      this.globalTrafficShapingHandler = globalTrafficShapingHandler;
      this.maxConnectionsPerHost =
          maxConnPerHost > 0 ? maxConnPerHost : DEFAULT_MAX_CONNECTIONS_PER_HOST;
      this.maxConnections = maxConn > 0 ? maxConn : DEFAULT_MAX_TOTAL_CONNECTIONS;
      if (parsedIdleTimeout != null) {
        setIdleTimeout(parsedIdleTimeout);
      }
    } catch (RuntimeException | Error failure) {
      // setIdleTimeout can still throw after the guard is taken (for example a sub-millisecond
      // timeout yields an eviction interval the scheduler rejects). The instance is not published
      // until initialize returns, so roll back the guard and the partially applied state: a failed
      // initialize leaves no eviction task running and does not report "already initialized" on a
      // later call.
      stopEvictionTask();
      this.idleTimeout = null;
      initialized.set(false);
      throw failure;
    }
  }

  /** Public no-argument constructor required by the {@link java.util.ServiceLoader} SPI. */
  public ConcurrentMapServerConnectionPool() {}

  @Override
  @Nullable
  public ProxyToServerConnection getOrCreateConnection(
      String serverHostAndPort,
      @Nullable InetSocketAddress chainedProxyAddress,
      ClientToProxyConnection clientConnection,
      HttpFilters initialFilters,
      HttpRequest initialHttpRequest) {
    ChainedProxy chainedProxy = resolveChainedProxy(initialHttpRequest, clientConnection);
    String poolKey = computePoolKey(serverHostAndPort, chainedProxyAddress);
    // A request the client sent inside a MITM'd CONNECT may only go over a connection that talks
    // TLS to the server as the MITM, and a plain request never over one (#866). A CONNECT sets
    // its connection up itself.
    @Nullable Boolean mitmEncryptionRequired =
        ProxyUtils.isCONNECT(initialHttpRequest) ? null : clientConnection.isMitming();
    ProxyToServerConnection available = borrowAvailableConnection(poolKey, mitmEncryptionRequired);
    if (available != null) {
      borrowCount.incrementAndGet();
      return available;
    }

    int currentHostCount =
        connectionCountByHostAndPort.computeIfAbsent(poolKey, k -> new AtomicInteger(0)).get();

    if (currentHostCount >= maxConnectionsPerHost) {
      LOG.warn(
          "Per-host connection limit reached for {}: {} connections, max is {}",
          poolKey,
          currentHostCount,
          maxConnectionsPerHost);
      return null;
    }

    if (totalConnectionsCreated.get() >= maxConnections) {
      LOG.warn(
          "Pool exhausted: {} connections created, max is {}",
          totalConnectionsCreated.get(),
          maxConnections);
      return null;
    }

    synchronized (this) {
      ProxyToServerConnection existingAvailable =
          borrowAvailableConnection(poolKey, mitmEncryptionRequired);
      if (existingAvailable != null) {
        return existingAvailable;
      }

      int hostCount =
          connectionCountByHostAndPort.computeIfAbsent(poolKey, k -> new AtomicInteger(0)).get();

      if (hostCount >= maxConnectionsPerHost) {
        LOG.warn(
            "Per-host limit reached after sync for {}: {} connections, max is {}",
            poolKey,
            hostCount,
            maxConnectionsPerHost);
        return null;
      }

      if (totalConnectionsCreated.get() >= maxConnections) {
        LOG.warn(
            "Pool exhausted after sync: {} connections created, max is {}",
            totalConnectionsCreated.get(),
            maxConnections);
        return null;
      }

      try {
        ProxyToServerConnection newConnection =
            ProxyToServerConnection.createForPool(
                proxyServer,
                this,
                clientConnection,
                serverHostAndPort,
                chainedProxy,
                initialFilters,
                initialHttpRequest,
                globalTrafficShapingHandler);

        if (newConnection != null) {
          connectionsByHostAndPort
              .computeIfAbsent(poolKey, k -> new ConcurrentHashMap<>())
              .put(newConnection, Boolean.TRUE);
          connectionCountByHostAndPort
              .computeIfAbsent(poolKey, k -> new AtomicInteger(0))
              .incrementAndGet();
          connectionKeys.put(newConnection, poolKey);
          totalConnectionsCreated.incrementAndGet();
          borrowCount.incrementAndGet();
          return newConnection;
        }
      } catch (java.net.UnknownHostException e) {
        LOG.warn("Failed to resolve host for {}", serverHostAndPort, e);
      }
    }
    return null;
  }

  @Override
  public void releaseConnection(ProxyToServerConnection connection) {
    if (connection == null) {
      return;
    }
    String poolKey = connectionKeys.get(connection);
    if (poolKey == null) {
      return;
    }
    ConcurrentMap<ProxyToServerConnection, Boolean> connections =
        connectionsByHostAndPort.get(poolKey);
    if (connections == null || !connections.containsKey(connection)) {
      return;
    }
    if (!connection.isConnected()) {
      removeConnection(connection);
      return;
    }
    returnCount.incrementAndGet();
    availableConnectionsByHostAndPort
        .computeIfAbsent(poolKey, k -> new ConcurrentLinkedQueue<>())
        .add(new PooledConnection(connection, System.currentTimeMillis()));
  }

  @Override
  public void registerPendingRequest(
      Channel channel,
      ClientToProxyConnection clientConnection,
      HttpRequest request,
      HttpFilters filters) {
    registerPendingRequest(channel, clientConnection, request, filters, null);
  }

  @Override
  public void registerPendingRequest(
      Channel channel,
      ClientToProxyConnection clientConnection,
      HttpRequest request,
      HttpFilters filters,
      @Nullable String requestId) {
    pendingRequestsByChannel
        .computeIfAbsent(channel, k -> new ConcurrentLinkedQueue<>())
        .add(new PendingRequest(clientConnection, request, filters, requestId));
  }

  @Override
  @Nullable
  public PendingRequest removePendingRequest(Channel channel) {
    final PendingRequest[] result = new PendingRequest[1];
    pendingRequestsByChannel.computeIfPresent(
        channel,
        (k, queue) -> {
          result[0] = queue.poll();
          return queue.isEmpty() ? null : queue;
        });
    return result[0];
  }

  @Override
  @Nullable
  public PendingRequest peekPendingRequest(Channel channel) {
    Queue<PendingRequest> queue = pendingRequestsByChannel.get(channel);
    if (queue == null || queue.isEmpty()) {
      return null;
    }
    return queue.peek();
  }

  @Override
  public void drainPendingRequests(Channel channel) {
    pendingRequestsByChannel.remove(channel);
  }

  @Override
  public void removeConnection(ProxyToServerConnection connection) {
    if (connection == null) {
      return;
    }
    String poolKey = connectionKeys.remove(connection);
    if (poolKey == null) {
      return;
    }
    ConcurrentMap<ProxyToServerConnection, Boolean> connections =
        connectionsByHostAndPort.get(poolKey);
    Queue<PooledConnection> available = availableConnectionsByHostAndPort.get(poolKey);
    if (connections != null) {
      if (connections.remove(connection) != null) {
        AtomicInteger count = connectionCountByHostAndPort.get(poolKey);
        if (count != null) {
          int newCount = count.decrementAndGet();
          if (newCount <= 0) {
            connectionCountByHostAndPort.remove(poolKey, count);
            connectionsByHostAndPort.remove(poolKey, connections);
            if (available != null) {
              availableConnectionsByHostAndPort.remove(poolKey, available);
            } else {
              availableConnectionsByHostAndPort.remove(poolKey);
            }
          }
        }
        totalConnectionsCreated.decrementAndGet();
      }
    }
    if (available != null) {
      available.removeIf(p -> p.connection == connection);
    }
  }

  @Override
  public void closeAll() {
    stopEvictionTask();
    evictionScheduler.shutdown();
    for (ConcurrentMap<ProxyToServerConnection, Boolean> connections :
        connectionsByHostAndPort.values()) {
      for (ProxyToServerConnection connection : connections.keySet()) {
        connection.close();
      }
    }
    connectionsByHostAndPort.clear();
    availableConnectionsByHostAndPort.clear();
    connectionCountByHostAndPort.clear();
    connectionKeys.clear();
    pendingRequestsByChannel.clear();
    totalConnectionsCreated.set(0);
  }

  @Override
  public int getMaxConnectionsPerHost() {
    return maxConnectionsPerHost;
  }

  @Override
  public int getMaxConnections() {
    return maxConnections;
  }

  @Override
  public void setIdleTimeout(@Nullable Duration idleTimeout) {
    this.idleTimeout = idleTimeout;
    if (idleTimeout != null && idleTimeout.toMillis() > 0) {
      startEvictionTask();
    } else {
      stopEvictionTask();
    }
  }

  @Override
  @Nullable
  public Duration getIdleTimeout() {
    return idleTimeout;
  }

  @Override
  public void setConnectionValidationEnabled(boolean validationEnabled) {
    this.connectionValidationEnabled = validationEnabled;
    LOG.info("Connection validation enabled: {}", validationEnabled);
  }

  @Override
  public boolean isConnectionValidationEnabled() {
    return connectionValidationEnabled;
  }

  @Override
  public PoolMetrics getMetrics() {
    int total = totalConnectionsCreated.get();
    int idle = availableConnectionsByHostAndPort.values().stream().mapToInt(q -> q.size()).sum();
    return new PoolMetrics(
        total,
        total - idle,
        idle,
        borrowCount.get(),
        returnCount.get(),
        evictionCount.get(),
        validationFailureCount.get());
  }

  private void startEvictionTask() {
    if (evictionTask != null && !evictionTask.isCancelled()) {
      return;
    }
    long intervalMillis = idleTimeout != null ? idleTimeout.toMillis() / 2 : 30_000;
    evictionTask =
        evictionScheduler.scheduleAtFixedRate(
            this::evictIdleConnections, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    LOG.info("Started idle connection eviction task with interval {}ms", intervalMillis);
  }

  private void stopEvictionTask() {
    if (evictionTask != null) {
      evictionTask.cancel(false);
      evictionTask = null;
      LOG.info("Stopped idle connection eviction task");
    }
  }

  private void evictIdleConnections() {
    if (idleTimeout == null || idleTimeout.toMillis() <= 0) {
      return;
    }
    long now = System.currentTimeMillis();
    long idleThreshold = now - idleTimeout.toMillis();
    int evicted = 0;

    for (String serverHostAndPort : availableConnectionsByHostAndPort.keySet()) {
      Queue<PooledConnection> queue = availableConnectionsByHostAndPort.get(serverHostAndPort);
      if (queue == null) {
        continue;
      }
      Queue<PooledConnection> toRemove = new ConcurrentLinkedQueue<>();
      for (PooledConnection pooled : queue) {
        if (pooled.releasedAt < idleThreshold) {
          toRemove.add(pooled);
          evicted++;
        }
      }
      for (PooledConnection pooled : toRemove) {
        queue.remove(pooled);
        removeConnection(pooled.connection);
        pooled.connection.close();
      }
    }
    if (evicted > 0) {
      evictionCount.addAndGet(evicted);
      LOG.debug("Evicted {} idle connections", evicted);
    }
  }

  @Nullable
  private ProxyToServerConnection borrowAvailableConnection(
      String poolKey, @Nullable Boolean mitmEncryptionRequired) {
    Queue<PooledConnection> queue = availableConnectionsByHostAndPort.get(poolKey);
    if (queue == null || queue.isEmpty()) {
      return null;
    }
    int checked = 0;
    int size = queue.size();
    while (checked < size) {
      PooledConnection pooled = queue.poll();
      if (pooled == null) {
        return null;
      }
      checked++;
      if (!pooled.connection.isConnected()) {
        removeConnection(pooled.connection);
        continue;
      }
      if (connectionValidationEnabled && !isConnectionValid(pooled.connection)) {
        validationFailureCount.incrementAndGet();
        removeConnection(pooled.connection);
        pooled.connection.close();
        LOG.debug("Connection validation failed, removing connection to {}", poolKey);
        continue;
      }
      if (pooled.connection.isAvailableForNewRequest()
          && (mitmEncryptionRequired == null
              || pooled.connection.isMitmEncrypted() == mitmEncryptionRequired)) {
        return pooled.connection;
      }
      queue.add(pooled);
    }
    return null;
  }

  private boolean isConnectionValid(ProxyToServerConnection connection) {
    return connection.isConnected() && connection.isAvailableForNewRequest();
  }

  @Nullable
  private ChainedProxy resolveChainedProxy(
      HttpRequest httpRequest, ClientToProxyConnection clientConnection) {
    ChainedProxyManager chainedProxyManager = proxyServer.getChainProxyManager();
    if (chainedProxyManager == null) {
      return null;
    }
    Queue<ChainedProxy> chainedProxies = new ConcurrentLinkedQueue<>();
    chainedProxyManager.lookupChainedProxies(
        httpRequest, chainedProxies, clientConnection.getClientDetails());
    if (chainedProxies.isEmpty()) {
      return null;
    }
    return chainedProxies.poll();
  }

  private static class PooledConnection {
    final ProxyToServerConnection connection;
    final long releasedAt;

    PooledConnection(ProxyToServerConnection connection, long releasedAt) {
      this.connection = connection;
      this.releasedAt = releasedAt;
    }
  }
}
