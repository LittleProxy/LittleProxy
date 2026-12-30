package org.littleshoot.proxy.impl;

import static java.util.Locale.ROOT;
import static java.util.Objects.requireNonNull;
import static org.littleshoot.proxy.impl.ConnectionState.AWAITING_CHUNK;
import static org.littleshoot.proxy.impl.ConnectionState.AWAITING_CONNECT_OK;
import static org.littleshoot.proxy.impl.ConnectionState.AWAITING_INITIAL;
import static org.littleshoot.proxy.impl.ConnectionState.CONNECTING;
import static org.littleshoot.proxy.impl.ConnectionState.DISCONNECTED;
import static org.littleshoot.proxy.impl.ConnectionState.DISCONNECT_REQUESTED;
import static org.littleshoot.proxy.impl.ConnectionState.HANDSHAKING;
import static org.littleshoot.proxy.impl.ConnectionState.NEGOTIATING_CONNECT;

import com.google.common.net.HostAndPort;
import com.google.errorprone.annotations.CheckReturnValue;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.haproxy.HAProxyCommand;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyProtocolVersion;
import io.netty.handler.codec.haproxy.HAProxyProxiedProtocol;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMessage;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpRequestEncoder;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.socksx.v4.DefaultSocks4CommandRequest;
import io.netty.handler.codec.socksx.v4.Socks4ClientDecoder;
import io.netty.handler.codec.socksx.v4.Socks4ClientEncoder;
import io.netty.handler.codec.socksx.v4.Socks4CommandResponse;
import io.netty.handler.codec.socksx.v4.Socks4CommandStatus;
import io.netty.handler.codec.socksx.v4.Socks4CommandType;
import io.netty.handler.codec.socksx.v5.DefaultSocks5CommandRequest;
import io.netty.handler.codec.socksx.v5.DefaultSocks5InitialRequest;
import io.netty.handler.codec.socksx.v5.DefaultSocks5PasswordAuthRequest;
import io.netty.handler.codec.socksx.v5.Socks5AddressType;
import io.netty.handler.codec.socksx.v5.Socks5AuthMethod;
import io.netty.handler.codec.socksx.v5.Socks5ClientEncoder;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponse;
import io.netty.handler.codec.socksx.v5.Socks5CommandResponseDecoder;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import io.netty.handler.codec.socksx.v5.Socks5CommandType;
import io.netty.handler.codec.socksx.v5.Socks5InitialResponse;
import io.netty.handler.codec.socksx.v5.Socks5InitialResponseDecoder;
import io.netty.handler.codec.socksx.v5.Socks5PasswordAuthResponse;
import io.netty.handler.codec.socksx.v5.Socks5PasswordAuthResponseDecoder;
import io.netty.handler.codec.socksx.v5.Socks5PasswordAuthStatus;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.traffic.GlobalTrafficShapingHandler;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import io.netty.util.concurrent.Future;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLProtocolException;
import javax.net.ssl.SSLSession;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.ActivityTracker;
import org.littleshoot.proxy.ChainedProxy;
import org.littleshoot.proxy.ChainedProxyAdapter;
import org.littleshoot.proxy.ChainedProxyManager;
import org.littleshoot.proxy.ChainedProxyType;
import org.littleshoot.proxy.FlowContext;
import org.littleshoot.proxy.FullFlowContext;
import org.littleshoot.proxy.HttpFilters;
import org.littleshoot.proxy.HttpFiltersAdapter;
import org.littleshoot.proxy.MitmManager;
import org.littleshoot.proxy.TransportProtocol;
import org.littleshoot.proxy.UnknownTransportProtocolException;
import org.littleshoot.proxy.extras.HAProxyMessageEncoder;
import org.littleshoot.proxy.extras.ProxyProtocolMessage;

/**
 * Represents a connection from our proxy to a server on the web. ProxyConnections are reused fairly
 * liberally, and can go from disconnected to connected, back to disconnected and so on.
 *
 * <p>Connecting a {@link ProxyToServerConnection} can involve more than just connecting the
 * underlying {@link Channel}. In particular, the connection may use encryption (i.e. TLS) and it
 * may also establish an HTTP CONNECT tunnel. The various steps involved in fully establishing a
 * connection are encapsulated in the property {@link #connectionFlow}, which is initialized in
 * {@link #initializeConnectionFlow()}.
 */
@Sharable
@NullMarked
public class ProxyToServerConnection extends ProxyConnection<HttpResponse> {
  // Pipeline handler names:
  private static final String HTTP_ENCODER_NAME = "encoder";
  private static final String HTTP_DECODER_NAME = "decoder";
  private static final String HTTP_PROXY_ENCODER_NAME = "proxy-protocol-encoder";
  private static final String HTTP_REQUEST_WRITTEN_MONITOR_NAME = "requestWrittenMonitor";
  private static final String HTTP_RESPONSE_READ_MONITOR_NAME = "responseReadMonitor";
  private static final String SOCKS_ENCODER_NAME = "socksEncoder";
  private static final String SOCKS_DECODER_NAME = "socksDecoder";
  private static final String MAIN_HANDLER_NAME = "handler";
  private final ClientToProxyConnection clientConnection;
  @Nullable private final ServerConnectionPool connectionPool;
  private final ProxyToServerConnection serverConnection = this;
  private volatile TransportProtocol transportProtocol;
  private volatile ChainedProxyType chainedProxyType;
  private volatile InetSocketAddress remoteAddress;
  private volatile InetSocketAddress localAddress;
  @Nullable private volatile AddressResolverGroup<?> remoteAddressResolver;
  @Nullable private volatile String username;
  @Nullable private volatile String password;
  private final String serverHostAndPort;
  @Nullable private volatile ChainedProxy chainedProxy;
  private final Queue<ChainedProxy> availableChainedProxies;

  /** The filters to apply to response/chunks received from server. */
  private volatile HttpFilters currentFilters;

  /**
   * Encapsulates the flow for establishing a connection, which can vary depending on how things are
   * configured.
   */
  @Nullable private volatile ConnectionFlow connectionFlow;

  /**
   * Disables SNI when initializing connection flow in {@link #initializeConnectionFlow()}. This
   * value is set to true when retrying a connection without SNI to work around Java's SNI handling
   * issue (see {@link #connectionFailed(Throwable)}).
   */
  private volatile boolean disableSni;

  /**
   * Flag to skip SSL when connecting to server. This is set to true when retrying after SSL
   * handshake fails with a non-SSL server (see {@link #connectionFailed(Throwable)}).
   */
  private volatile boolean disableSslForNonTls;

  /**
   * While we're in the process of connecting, it's possible that we'll receive a new message to
   * write. Rather than blocking the calling (Netty event loop) thread until the connection is
   * established (see issue #827), such messages are queued here and flushed once the connection
   * flow completes. If the connection ultimately fails, the queued messages are released.
   */
  private final Object connectLock = new Object();

  /** Messages received while the connection was still being established, in arrival order. */
  private final Queue<PendingWrite> pendingWrites = new ConcurrentLinkedQueue<>();

  /** A message deferred until the connection is established, together with its result promise. */
  private static final class PendingWrite {
    private final Object message;
    private final ChannelPromise promise;

    /**
     * The client connection that queued this message. Captured at enqueue time because for a pooled
     * connection {@code currentClientConnectionForRequest} can change before the message is
     * flushed.
     */
    @Nullable private final ClientToProxyConnection clientConnection;

    /**
     * The filters active when this message was queued. Captured so that a pipelined request which
     * arrives later cannot make this message's callbacks run against the wrong filters.
     */
    private final HttpFilters filters;

    /** The identifier of the request this message belongs to, if it is a request. */
    @Nullable private final String requestId;

    PendingWrite(
        Object message,
        ChannelPromise promise,
        @Nullable ClientToProxyConnection clientConnection,
        HttpFilters filters,
        @Nullable String requestId) {
      this.message = message;
      this.promise = promise;
      this.clientConnection = clientConnection;
      this.filters = filters;
      this.requestId = requestId;
    }
  }

  /**
   * This is the initial request received prior to connecting. We keep track of it so that we can
   * process it after connection finishes.
   */
  @Nullable private volatile HttpRequest initialRequest;

  /** The last {@link #initialRequest} that was released, so that it is never released twice. */
  private final AtomicReference<HttpRequest> releasedInitialRequest = new AtomicReference<>();

  /** The filters active when {@link #initialRequest} was received. */
  @Nullable private volatile HttpFilters initialRequestFilters;

  /**
   * The filters of the request that last started a connection flow. Unlike {@link
   * #initialRequestFilters} it is not cleared when a failed attempt gives up, so the failure is
   * still reported to the filters that were told the connection started.
   */
  @Nullable private volatile HttpFilters flowOwnerFilters;

  /**
   * The identifier of {@link #initialRequest}, captured together with {@link
   * #initialRequestFilters} and, like them, kept across connection retries.
   */
  @Nullable private volatile String initialRequestId;

  /**
   * The {@link #initialRequest} whose client gave up on it while this connection was still
   * connecting for it (see {@link #abandonInitialRequest}). A connection flow that ends after that
   * doesn't forward the request, and closes the connection without retrying unless another client
   * queued messages on it in the meantime.
   */
  @Nullable private volatile AbandonedRequest abandonedInitialRequest;

  /** A request, and the client that gave up on it. */
  private static final class AbandonedRequest {
    private final HttpRequest request;
    private final ClientToProxyConnection client;

    private AbandonedRequest(HttpRequest request, ClientToProxyConnection client) {
      this.request = request;
      this.client = client;
    }
  }

  /**
   * Seeds the initial request. Package-private so tests can exercise {@link
   * #connectionSucceeded(ClientToProxyConnection, boolean)} without driving a real connection flow.
   */
  void setInitialRequest(@Nullable HttpRequest initialRequest) {
    this.initialRequest = initialRequest;
  }

  /**
   * Seeds the filters captured for the initial request. Package-private so tests can drive a {@link
   * #connectionFailed(Throwable)} retry without a full request round-trip.
   */
  void setInitialRequestFilters(@Nullable HttpFilters filters) {
    this.initialRequestFilters = filters;
    this.flowOwnerFilters = filters;
  }

  /**
   * Seeds the connection flow. Package-private so tests can exercise {@link #disconnected()}
   * without driving a real {@code Bootstrap} connect.
   */
  void setConnectionFlow(@Nullable ConnectionFlow connectionFlow) {
    this.connectionFlow = connectionFlow;
  }

  /**
   * Keeps track of HttpRequests that have been issued so that we can associate them with responses
   * that we get back
   */
  @Nullable private volatile HttpRequest currentHttpRequest;

  /**
   * {@link #writeHttp} sets {@link #currentHttpRequest} on the client-to-proxy event loop, while
   * responses complete on this connection's event loop, so clearing it must not overwrite a request
   * written in the meantime (#858).
   */
  private static final AtomicReferenceFieldUpdater<ProxyToServerConnection, HttpRequest>
      CURRENT_HTTP_REQUEST =
          AtomicReferenceFieldUpdater.newUpdater(
              ProxyToServerConnection.class, HttpRequest.class, "currentHttpRequest");

  /**
   * The request the response being read answers, and its filters. Unlike {@link
   * #currentHttpRequest} and {@link #currentFilters}, the next request can't replace them while the
   * response is being read (#858). Cleared once the response completes, so that a connection does
   * not keep its last request and filters reachable while it sits idle in the pool.
   */
  @Nullable private volatile HttpRequest answeredRequest;

  private volatile HttpFilters answeredFilters;

  /** The identifier of {@link #answeredRequest}, or null when no tracker is registered. */
  @Nullable private volatile String answeredRequestId;

  /**
   * Requests written to a non-pooled connection whose responses haven't started yet, oldest first,
   * each with the filters that were current when it was written. A client can pipeline its next
   * request before the previous response arrives, so neither {@link #currentHttpRequest} nor {@link
   * #currentFilters} reliably names the request a response answers (#863). Pooled connections keep
   * the same queue in the {@link ServerConnectionPool}.
   *
   * <p>Only requests that get an ordinary response are queued: the messages that set up the
   * connection (such as the CONNECT to a chained proxy) are written with {@link #writeToChannel}
   * and answered within the {@link ConnectionFlow}.
   */
  private final Queue<PendingRequest> unansweredRequests = new ConcurrentLinkedQueue<>();

  /**
   * True while reading the chunks of a 1xx interim response, which doesn't answer the request: the
   * final response follows it.
   */
  private boolean readingInterimResponse;

  /**
   * While we're doing a chunked transfer, this keeps track of the initial HttpResponse object for
   * our transfer (which is useful for its headers).
   */
  @Nullable private volatile HttpResponse currentHttpResponse;

  /**
   * Whether this connection is being closed because the server didn't answer a request within the
   * idle timeout. {@link #disconnected()} then answers 504 instead of 502. Only accessed on this
   * connection's event loop.
   */
  private boolean closingAfterResponseTimeout;

  /**
   * For pooled connections, tracks the client connection that made the current request. This is set
   * before writing a request and cleared after the response is complete.
   */
  @Nullable private volatile ClientToProxyConnection currentClientConnectionForRequest;

  /** Limits bandwidth when throttling is enabled. */
  private final GlobalTrafficShapingHandler trafficHandler;

  /**
   * When true, this connection is managed by the shared pool and has upstream TLS established
   * (MITM). The connection should not be auto-released to pool after individual HTTP responses; it
   * stays attached to the client's MITM session until the client disconnects.
   */
  private volatile boolean mitmPooled;

  /**
   * When true, this connection should be released to the pool immediately after the connection flow
   * completes. Used in per-request MITM mode (Phase 2) so the CONNECT-created connection is
   * available for subsequent HTTP requests via pool.getOrCreateConnection().
   */
  private volatile boolean releaseToPoolOnConnectComplete;

  /** See {@link #isMitmEncrypted()}. */
  private volatile boolean mitmEncrypted;

  /** Create a new ProxyToServerConnection. */
  @Nullable
  @CheckReturnValue
  static ProxyToServerConnection create(
      DefaultHttpProxyServer proxyServer,
      ClientToProxyConnection clientConnection,
      String serverHostAndPort,
      HttpFilters initialFilters,
      HttpRequest initialHttpRequest,
      GlobalTrafficShapingHandler globalTrafficShapingHandler)
      throws UnknownHostException {
    Queue<ChainedProxy> chainedProxies = new ConcurrentLinkedQueue<>();
    ChainedProxyManager chainedProxyManager = proxyServer.getChainProxyManager();
    if (chainedProxyManager != null) {
      chainedProxyManager.lookupChainedProxies(
          initialHttpRequest, chainedProxies, clientConnection.getClientDetails());
      if (chainedProxies.isEmpty()) {
        // ChainedProxyManager returned no proxies, can't connect
        return null;
      }
    }
    return new ProxyToServerConnection(
        proxyServer,
        clientConnection,
        serverHostAndPort,
        chainedProxies.poll(),
        chainedProxies,
        initialFilters,
        globalTrafficShapingHandler);
  }

  private ProxyToServerConnection(
      DefaultHttpProxyServer proxyServer,
      ClientToProxyConnection clientConnection,
      String serverHostAndPort,
      ChainedProxy chainedProxy,
      Queue<ChainedProxy> availableChainedProxies,
      HttpFilters initialFilters,
      GlobalTrafficShapingHandler globalTrafficShapingHandler)
      throws UnknownHostException {
    super(DISCONNECTED, proxyServer, true);
    this.clientConnection = clientConnection;
    this.connectionPool = null;
    this.serverHostAndPort = serverHostAndPort;
    this.chainedProxy = chainedProxy;
    this.availableChainedProxies = availableChainedProxies;
    this.trafficHandler = globalTrafficShapingHandler;
    this.currentFilters = initialFilters;
    this.answeredFilters = initialFilters;

    // Report connection status to HttpFilters
    currentFilters.proxyToServerConnectionQueued();

    setupConnectionParameters();
  }

  /** Create a new ProxyToServerConnection that is managed by a shared pool. */
  @Nullable
  @CheckReturnValue
  static ProxyToServerConnection createForPool(
      DefaultHttpProxyServer proxyServer,
      ServerConnectionPool connectionPool,
      ClientToProxyConnection clientConnection,
      String serverHostAndPort,
      @Nullable ChainedProxy chainedProxy,
      HttpFilters initialFilters,
      HttpRequest initialHttpRequest,
      GlobalTrafficShapingHandler globalTrafficShapingHandler)
      throws UnknownHostException {
    Queue<ChainedProxy> chainedProxies = new ConcurrentLinkedQueue<>();
    ChainedProxy resolvedChainedProxy = chainedProxy;
    ChainedProxyManager chainedProxyManager = proxyServer.getChainProxyManager();
    if (chainedProxyManager != null) {
      chainedProxyManager.lookupChainedProxies(
          initialHttpRequest, chainedProxies, clientConnection.getClientDetails());
      if (chainedProxies.isEmpty() && resolvedChainedProxy == null) {
        return null;
      }
      if (resolvedChainedProxy != null) {
        chainedProxies.remove(resolvedChainedProxy);
      } else {
        resolvedChainedProxy = chainedProxies.poll();
      }
    }
    return new ProxyToServerConnection(
        proxyServer,
        connectionPool,
        clientConnection,
        serverHostAndPort,
        resolvedChainedProxy,
        chainedProxies,
        initialFilters,
        globalTrafficShapingHandler);
  }

  /** Constructor for pooled connections. */
  private ProxyToServerConnection(
      DefaultHttpProxyServer proxyServer,
      ServerConnectionPool connectionPool,
      ClientToProxyConnection clientConnection,
      String serverHostAndPort,
      ChainedProxy chainedProxy,
      Queue<ChainedProxy> availableChainedProxies,
      HttpFilters initialFilters,
      GlobalTrafficShapingHandler globalTrafficShapingHandler)
      throws UnknownHostException {
    super(DISCONNECTED, proxyServer, true);
    this.clientConnection = clientConnection;
    this.connectionPool = connectionPool;
    this.serverHostAndPort = serverHostAndPort;
    this.chainedProxy = chainedProxy;
    this.availableChainedProxies = availableChainedProxies;
    this.trafficHandler = globalTrafficShapingHandler;
    this.currentFilters = initialFilters;
    this.answeredFilters = initialFilters;

    // Report connection status to HttpFilters
    currentFilters.proxyToServerConnectionQueued();

    setupConnectionParameters();
  }

  /** Returns true if this connection is currently connected. */
  public boolean isConnected() {
    return is(ConnectionState.AWAITING_CHUNK)
        || is(ConnectionState.AWAITING_CONNECT_OK)
        || is(ConnectionState.AWAITING_INITIAL)
        || is(ConnectionState.NEGOTIATING_CONNECT);
  }

  /** The request whose response this connection reads next, or null if there is none. */
  @Nullable HttpRequest currentHttpRequest() {
    return currentHttpRequest;
  }

  /**
   * Returns true if this connection is available to handle a new request. A connection is available
   * if it's connected and not currently processing another request.
   */
  public boolean isAvailableForNewRequest() {
    if (!isConnected()) {
      return false;
    }
    // Check if we're currently idle (not processing a request)
    return currentHttpRequest == null && currentHttpResponse == null;
  }

  public boolean isManagedByPool() {
    return connectionPool != null;
  }

  void setMitmPooled(boolean mitmPooled) {
    this.mitmPooled = mitmPooled;
  }

  /**
   * Gets the client connection to use for this request. If a connection pool is being used, this
   * will resolve to the correct client connection based on the pending request. For non-pooled
   * connections (CONNECT requests), this returns the direct clientConnection reference.
   */
  ClientToProxyConnection getClientConnection() {
    // For pooled connections, use the current client connection if set
    // For non-pooled connections (CONNECT), use the direct reference
    if (connectionPool != null && currentClientConnectionForRequest != null) {
      return currentClientConnectionForRequest;
    }
    return clientConnection;
  }

  /** Closes this server connection. */
  public void close() {
    if (channel != null) {
      channel.close();
    }
  }

  /**
   * Closes this shared pooled connection if it is still serving {@code client}, which gave up on
   * {@code request} (its {@link org.littleshoot.proxy.HttpFilters#requestTimeout()} is up) and is
   * closing. Closing the client doesn't close a shared pooled connection: it would stay borrowed
   * until the server finished the response, or until the idle timeout if the server stalled, and
   * with a per-host limit later requests would get 502 in the meantime.
   *
   * <p>The connection serves the client while it connects for the client's request, and from the
   * client's first request until the response to its last one is complete. A client that only
   * borrowed a connection still connecting for another client's request (a pool may lend one) has
   * nothing but queued messages on it, which its disconnect drops: the connection is left to that
   * other request. Any request of the client counts, not only {@code request}: the client is
   * closing, so none of them will be answered. The check runs on this connection's event loop,
   * where {@link #markResponseComplete()} hands the connection back to the pool: if it still serves
   * the client there, no other client can have borrowed it.
   *
   * <p>A connection still connecting for {@code request} may not even have a channel yet: {@link
   * #abandonInitialRequest} marks it first, so that its connection flow doesn't forward the request
   * when it ends.
   *
   * <p>Closes at once rather than with {@link #disconnect()}: a server that stalled may not be
   * reading the request either, and the pending output would never drain.
   */
  void closeIfStillServing(ClientToProxyConnection client, HttpRequest request) {
    if (connectionPool == null) {
      return;
    }
    Channel ch = channel;
    if (ch == null) {
      return;
    }
    try {
      ch.eventLoop()
          .execute(
              () -> {
                if ((isConnecting()
                        && initialRequest == request
                        && currentClientConnectionForRequest == client)
                    || hasRequestInFlightFor(client)) {
                  LOG.debug("Closing pooled connection abandoned by its client: {}", this);
                  ch.close();
                }
              });
    } catch (RejectedExecutionException e) {
      LOG.debug("Not closing the pooled connection: event loop is shutting down", e);
    }
  }

  /**
   * Marks {@code request}, if this pooled connection is still connecting for it, as given up by
   * {@code client}: a connection flow ending after this doesn't forward the request, and closes the
   * connection without retrying, unless another client borrowed it in the meantime and queued
   * messages on it (see {@link #clientGaveUpOnInitialRequest()}). Call it before anything else that
   * handles the timed-out request, such as its filters' timeout callback, which may take a while:
   * the request must not be forwarded after the client was told it timed out.
   */
  void abandonInitialRequest(ClientToProxyConnection client, HttpRequest request) {
    if (connectionPool == null) {
      return;
    }
    // Under connectLock, like the forwarding decision in connectionSucceeded(): marked before that
    // decision, the request is not forwarded. write() takes the lock on the client's event loop
    // too.
    synchronized (connectLock) {
      if (initialRequest == request) {
        abandonedInitialRequest = new AbandonedRequest(request, client);
      }
    }
  }

  /**
   * Whether a request of {@code client} was written on this established connection and its response
   * isn't complete yet.
   */
  boolean hasRequestInFlightFor(ClientToProxyConnection client) {
    return currentClientConnectionForRequest == client
        && !isConnecting()
        && (currentHttpRequest != null || answeredRequest != null);
  }

  /**
   * Whether the client of {@link #initialRequest} gave up on it (see {@link
   * #abandonInitialRequest}) and the connection flow, now ending, has nobody else to serve. Drops
   * the messages that client queued, in case its disconnect hasn't done so yet. Other clients'
   * queued messages are kept: a pool may lend a connection that is still connecting.
   *
   * @return true if no other client queued messages either: the connection is of no use
   */
  private boolean clientGaveUpOnInitialRequest() {
    AbandonedRequest abandoned = abandonedInitialRequest;
    if (abandoned == null || abandoned.request != initialRequest) {
      return false;
    }
    failPendingWritesFor(abandoned.client);
    synchronized (connectLock) {
      return pendingWrites.isEmpty();
    }
  }

  /**
   * Whether the client of {@link #initialRequest} gave up on it: see {@link
   * #abandonInitialRequest}.
   */
  private boolean initialRequestAbandoned() {
    AbandonedRequest abandoned = abandonedInitialRequest;
    return abandoned != null && abandoned.request == initialRequest;
  }

  /**
   * Whether {@code client} gave up on {@link #initialRequest}: see {@link #abandonInitialRequest}.
   * Another client that borrowed this connection still gets its own answer.
   */
  boolean initialRequestAbandonedBy(ClientToProxyConnection client) {
    AbandonedRequest abandoned = abandonedInitialRequest;
    return abandoned != null && abandoned.request == initialRequest && abandoned.client == client;
  }

  /* *************************************************************************
   * Lifecycle
   **************************************************************************/

  @Override
  protected void connected() {
    super.connected();
    recordServerConnected();
  }

  /* *************************************************************************
   * Reading
   **************************************************************************/

  @Override
  protected void read(Object msg) {
    if (isConnecting()) {
      // When in the middle of connecting (e.g., during CONNECT tunnel establishment),
      // we need to pass the CONNECT response through the HttpFilters before handling
      // it in the connection flow. This fixes issue #77:
      // https://github.com/LittleProxy/LittleProxy/issues/77
      if (msg instanceof HttpObject) {
        HttpObject httpObject = (HttpObject) msg;
        currentFilters.serverToProxyResponseReceiving();

        HttpObject filteredHttpObject = currentFilters.serverToProxyResponse(httpObject);
        if (filteredHttpObject == null) {
          LOG.debug("Filter returned null, forcing disconnect");
          try {
            flowFilters().proxyToServerConnectionFailed();
          } catch (Exception e) {
            LOG.error("Filter failed in proxyToServerConnectionFailed", e);
          }
          become(DISCONNECT_REQUESTED);
          // Terminate the attempt explicitly. DISCONNECT_REQUESTED is not a connecting state, so a
          // later disconnected() will not settle the flow, and nothing else would ever release the
          // writes queued while connecting (nor the read-gate holds they took).
          ConnectionFlow flow = connectionFlow;
          if (flow != null) {
            flow.fail(new IOException("Filter rejected the upstream response while connecting"));
          } else {
            failPendingWrites(new IOException("Filter rejected the upstream response"));
          }
          return;
        }

        currentFilters.serverToProxyResponseReceived();

        // Pass the filtered message to the connection flow
        LOG.debug(
            "In the middle of connecting, forwarding filtered message to connection flow: {}",
            filteredHttpObject);
        connectionFlow.read(filteredHttpObject);
      } else {
        // Raw data (e.g., for tunneling) - pass directly to connection flow
        LOG.debug(
            "In the middle of connecting, forwarding raw message to connection flow: {}", msg);
        connectionFlow.read(msg);
      }
    } else {
      super.read(msg);
    }
  }

  @Override
  protected void readHAProxyMessage(HAProxyMessage msg) {
    // NO-OP,
    // We never expect server to send a proxy protocol message.
  }

  @Override
  ConnectionState readHTTPInitial(HttpResponse httpResponse) {
    LOG.debug("Received raw response: {}", httpResponse);

    if (httpResponse.decoderResult().isFailure()) {
      LOG.debug(
          "Could not parse response from server. Decoder result: {}",
          httpResponse.decoderResult().toString());

      // create a "substitute" Bad Gateway response from the server, since we couldn't understand
      // what the actual
      // response from the server was. set the keep-alive on the substitute response to false so the
      // proxy closes
      // the connection to the server, since we don't know what state the server thinks the
      // connection is in.
      FullHttpResponse substituteResponse =
          ProxyUtils.createFullHttpResponse(
              HttpVersion.HTTP_1_1,
              HttpResponseStatus.BAD_GATEWAY,
              "Unable to parse response from server");
      HttpUtil.setKeepAlive(substituteResponse, false);
      httpResponse = substituteResponse;
    }

    // A 1xx interim response is followed by the final response to the same request, so it doesn't
    // complete the request.
    boolean interim = isInterimResponse(httpResponse);

    // For pooled connections, look up the pending request to get the correct client connection
    // This supports HTTP pipelining where multiple requests are sent and responses come back in
    // order. An interim response only peeks: the request stays queued for its final response, but
    // the interim response must still go through that request's filters, not a later one's.
    if (connectionPool != null && channel != null) {
      PendingRequest pendingRequest =
          interim
              ? connectionPool.peekPendingRequest(channel)
              : connectionPool.removePendingRequest(channel);
      if (pendingRequest != null) {
        this.currentClientConnectionForRequest = pendingRequest.getClientConnection();
        this.currentHttpRequest = pendingRequest.getRequest();
        this.currentFilters = pendingRequest.getFilters();
      }
      answeredRequest = currentHttpRequest;
      answeredFilters = currentFilters;
      answeredRequestId = pendingRequest != null ? pendingRequest.getRequestId() : null;
    } else {
      // Not currentHttpRequest/currentFilters: a pipelined request may already have replaced them.
      PendingRequest answered = interim ? unansweredRequests.peek() : unansweredRequests.poll();
      if (answered != null) {
        answeredRequest = answered.getRequest();
        answeredFilters = answered.getFilters();
        answeredRequestId = answered.getRequestId();
      } else {
        answeredRequest = currentHttpRequest;
        answeredFilters = currentFilters;
        answeredRequestId = null;
      }
    }

    if (!interim) {
      answeredFilters.serverToProxyResponseReceiving();
    }

    rememberCurrentResponse(httpResponse);
    respondWith(httpResponse);

    if (ProxyUtils.isChunked(httpResponse)) {
      readingInterimResponse = interim;
      return AWAITING_CHUNK;
    } else {
      if (!interim) {
        answeredFilters.serverToProxyResponseReceived();
        markResponseComplete();
      }

      return AWAITING_INITIAL;
    }
  }

  /** The identifier of the oldest request on this connection still waiting for its response. */
  @Nullable
  private String oldestPendingRequestId() {
    PendingRequest oldest =
        connectionPool != null && channel != null
            ? connectionPool.peekPendingRequest(channel)
            : unansweredRequests.peek();
    return oldest != null ? oldest.getRequestId() : null;
  }

  /**
   * A 1xx response other than {@code 101 Switching Protocols}, which is the final response to its
   * request.
   */
  static boolean isInterimResponse(HttpResponse response) {
    int code = response.status().code();
    return code >= 100 && code < 200 && code != HttpResponseStatus.SWITCHING_PROTOCOLS.code();
  }

  @Override
  protected void readHTTPChunk(HttpContent chunk) {
    respondWith(chunk);
  }

  @Override
  protected void readRaw(ByteBuf buf) {
    getClientConnection().write(buf);
  }

  /**
   * Responses to HEAD requests aren't supposed to have content, but Netty doesn't know that any
   * given response is to a HEAD request, so it needs to be told that there's no content so that it
   * doesn't hang waiting for it.
   *
   * <p>See the documentation for {@link HttpResponseDecoder} for information about why HEAD
   * requests need special handling.
   *
   * <p>Thanks to <a href="https://github.com/nataliakoval">nataliakoval</a> for pointing out that
   * with connections being reused as they are, this needs to be sensitive to the current request.
   */
  private class HeadAwareHttpResponseDecoder extends HttpResponseDecoder {

    public HeadAwareHttpResponseDecoder(
        int maxInitialLineLength, int maxHeaderSize, int maxChunkSize) {
      super(maxInitialLineLength, maxHeaderSize, maxChunkSize);
    }

    @Override
    protected boolean isContentAlwaysEmpty(HttpMessage httpMessage) {
      // Runs while the response's headers are decoded, before readHTTPInitial takes its request
      // off the queue, so the oldest unanswered request is the one this response answers.
      PendingRequest oldestUnanswered = unansweredRequests.peek();
      HttpRequest answering =
          oldestUnanswered != null ? oldestUnanswered.getRequest() : currentHttpRequest;
      // The request can be null when this proxy is
      // negotiating a CONNECT request with a chained proxy
      // while it is running as a MITM. Since the response to a
      // CONNECT request does not have any content, we return true.
      if (answering == null) {
        return true;
      } else {
        return ProxyUtils.isHEAD(answering) || super.isContentAlwaysEmpty(httpMessage);
      }
    }
  }

  /* *************************************************************************
   * Writing
   **************************************************************************/

  /**
   * Like {@link #write(Object)} and also sets the current filters to the given value. A request is
   * paired with {@code filters} themselves, not with {@link #currentFilters}: the connection flow
   * can switch that field to another request's filters before this write reaches {@link
   * #connectLock} (#863).
   */
  void write(Object msg, HttpFilters filters) {
    write(msg, filters, null);
  }

  /**
   * Like {@link #write(Object, HttpFilters)}, also pairing a request with its identifier so that
   * {@link org.littleshoot.proxy.ActivityTracker}s get it with the response.
   *
   * @param requestId the identifier of the request being written, or null when no tracker is
   *     registered or the message is not a request
   */
  void write(Object msg, HttpFilters filters, @Nullable String requestId) {
    currentFilters = filters;
    writeWithFilters(msg, filters, requestId);
  }

  @Override
  ChannelFuture write(Object msg) {
    return writeWithFilters(msg, currentFilters, null);
  }

  private ChannelFuture writeWithFilters(
      Object msg, HttpFilters filters, @Nullable String requestId) {
    LOG.debug("Requested write of {}", msg);

    if (msg instanceof ReferenceCounted) {
      LOG.debug("Retaining reference counted message");
      ((ReferenceCounted) msg).retain();
    }

    boolean needsReuseFlow =
        msg instanceof HttpRequest
            && ProxyUtils.isCONNECT((HttpRequest) msg)
            && !is(DISCONNECTED)
            && connectionPool != null;

    if ((is(DISCONNECTED) || needsReuseFlow) && msg instanceof HttpRequest) {
      LOG.debug("Currently disconnected, connect and then write the message");
      // Remember the filters for this request; connectAndWrite() must not re-capture them, because
      // on a chained-proxy/SSL retry it is called again with the same initial request while a
      // pipelined request may already have switched currentFilters.
      this.initialRequestFilters = filters;
      this.flowOwnerFilters = filters;
      this.initialRequestId = requestId;
      connectAndWrite((HttpRequest) msg);
      return getClientConnection().channel.newSucceededFuture();
    } else {
      // Always take connectLock. connectionSucceeded() holds it for its whole body (become
      // AWAITING_INITIAL, resume reading, write the initial request, flush queued writes), so a
      // chunk read as soon as reading resumes cannot overtake the initial request or the queued
      // writes. The lock is uncontended once the connection is established.
      synchronized (connectLock) {
        if (isConnecting()) {
          LOG.debug(
              "Attempted to write while still in the process of connecting, deferring until connected.");
          // Do not block the calling event-loop thread waiting for the connection to be
          // established (issue #827). Queue the message and complete its promise when the
          // connection flow succeeds (flushPendingWrites) or fails (failPendingWrites).
          ClientToProxyConnection client = getClientConnection();
          // Stop reading from the client that queued this message and take one read-gate hold on
          // it, released exactly once when the message is flushed, dropped or failed. The client
          // that queues a message is not necessarily the client that started the connection flow:
          // a pooled connection can be borrowed while it is still connecting, and then both
          // clients must get their reads back.
          client.deferredWriteQueued();
          ChannelPromise promise = client.channel.newPromise();
          pendingWrites.add(new PendingWrite(msg, promise, client, filters, requestId));
          return promise;
        }
      }

      // only write this message if a connection was established and is not in the process of
      // disconnecting or
      // already disconnected
      if (isConnecting() || getCurrentState().isDisconnectingOrDisconnected()) {
        LOG.debug(
            "Connection failed or timed out while waiting to write message to server. Message will be discarded: {}",
            msg);
        if (msg instanceof ReferenceCounted) {
          // fix: when connection was disconnecting or disconnected, retain() the refCnt = 2, can
          // not release the msg , final leading to OutOfDirectMemoryError.
          ((ReferenceCounted) msg).release();
        }
        return channel.newFailedFuture(
            new Exception(
                "Connection failed or timed out while waiting to write message to server. Message will be discarded."));
      }

      LOG.debug("Using existing connection to: {}", remoteAddress);
      return doWrite(msg, filters, requestId);
    }
  }

  /**
   * Writes any messages that arrived while the connection was still being established. Called once
   * the {@link ConnectionFlow} has completed successfully.
   *
   * <p>Must be called while holding {@link #connectLock}: {@link ConnectionFlow#succeed()} does so,
   * and that lock is what keeps the initial request and the queued messages ahead of a concurrent
   * {@link #write(Object)} on an already-established connection. {@link
   * #connectionSucceeded(ClientToProxyConnection, boolean)} also takes the lock itself so direct
   * callers are covered.
   *
   * <p>A message whose originating client has since disconnected is dropped rather than sent
   * upstream. Shared-pool connections are not tracked in the client's {@code
   * serverConnectionsByHostAndPort}, so without this check a pooled connection that completes its
   * connection flow after the client is gone would flush that client's queued data.
   *
   * <p>Each queued message holds one read gate on its originating client (see {@link
   * ClientToProxyConnection#deferredWriteQueued()}); this releases them once the queue is written.
   */
  void flushPendingWrites() {
    assert Thread.holdsLock(connectLock)
        : "flushPendingWrites must be called while holding connectLock to preserve ordering";
    List<ClientToProxyConnection> readGatesToRelease = new ArrayList<>();
    PendingWrite pending;
    while ((pending = pendingWrites.poll()) != null) {
      final PendingWrite queued = pending;
      ClientToProxyConnection targetClient = queued.clientConnection;
      if (targetClient == null || targetClient.getCurrentState().isDisconnectingOrDisconnected()) {
        releasePendingWrite(queued);
        queued.promise.tryFailure(
            new Exception("Client disconnected before pending message could be written"));
      } else {
        try {
          // Restore the per-request state captured at enqueue time so this write and its callbacks
          // run against the originating client and filters, not whatever request came last.
          currentFilters = queued.filters;
          setCurrentClientConnectionForRequest(queued.clientConnection);
          doWrite(queued.message, queued.filters, queued.requestId)
              .addListener(
                  future -> {
                    if (future.isSuccess()) {
                      queued.promise.trySuccess(null);
                    } else {
                      queued.promise.tryFailure(future.cause());
                    }
                  });
        } catch (Throwable t) {
          // doWrite threw before taking ownership of the message; release the reference retained
          // by write() so the buffer does not leak.
          releasePendingWrite(queued);
          queued.promise.tryFailure(t);
        }
      }
      if (targetClient != null) {
        readGatesToRelease.add(targetClient);
      }
    }
    // Release the holds only once the whole queue has been written: resuming reading can deliver
    // more of the request, and those messages must not overtake the ones still queued above.
    for (ClientToProxyConnection client : readGatesToRelease) {
      client.deferredWriteFinished();
    }
  }

  /**
   * Fails and releases only the writes queued by the given client, leaving other clients' queued
   * writes untouched. Used when a client disconnects while its write is still queued on a shared
   * pooled connection, which is not tracked in the client's {@code serverConnectionsByHostAndPort}.
   */
  void failPendingWritesFor(ClientToProxyConnection client) {
    synchronized (connectLock) {
      Iterator<PendingWrite> queued = pendingWrites.iterator();
      while (queued.hasNext()) {
        PendingWrite pending = queued.next();
        if (pending.clientConnection == client) {
          queued.remove();
          releasePendingWrite(pending);
          pending.promise.tryFailure(
              new Exception("Client disconnected before pending message could be written"));
          releaseReadGate(pending.clientConnection);
        }
      }
    }
  }

  /** Releases the reference retained by {@link #write(Object)} for a queued message. */
  private static void releasePendingWrite(PendingWrite pending) {
    if (pending.message instanceof ReferenceCounted) {
      ((ReferenceCounted) pending.message).release();
    }
  }

  /** Releases one read-gate hold taken by {@link ClientToProxyConnection#deferredWriteQueued()}. */
  private static void releaseReadGate(@Nullable ClientToProxyConnection client) {
    if (client != null) {
      client.deferredWriteFinished();
    }
  }

  /**
   * Releases and fails any messages queued while the connection was being established. Called when
   * the connection has failed permanently, so that retained buffers are not leaked.
   *
   * <p>This is a plain drain: it deliberately does not change the connection state. Firing a {@code
   * become(DISCONNECTED)} here would notify filters of a failed connection even when the client
   * merely dropped, and (with a shared MITM pool) would hand the pool a connection marked
   * DISCONNECTED whose channel and {@link ConnectionFlow} are still live. No state change is needed
   * because only the client's event loop and the connection flow write to this connection, and both
   * are serialized with this drain by {@link #connectLock}.
   */
  void failPendingWrites(@Nullable Throwable cause) {
    Throwable failure =
        cause != null
            ? cause
            : new Exception("Connection failed before pending message could be written");
    synchronized (connectLock) {
      PendingWrite pending;
      while ((pending = pendingWrites.poll()) != null) {
        releasePendingWrite(pending);
        pending.promise.tryFailure(failure);
        releaseReadGate(pending.clientConnection);
      }
    }
  }

  /**
   * Writes a message of the request that {@code filters} belong to. A request is first recorded as
   * waiting for its response, paired with {@code filters}, so that it is recorded before its
   * response can arrive.
   */
  ChannelFuture doWrite(Object msg, HttpFilters filters) {
    return doWrite(msg, filters, null);
  }

  /** Like {@link #doWrite(Object, HttpFilters)}, pairing a request with its identifier. */
  ChannelFuture doWrite(Object msg, HttpFilters filters, @Nullable String requestId) {
    if (msg instanceof HttpRequest) {
      HttpRequest request = (HttpRequest) msg;
      if (connectionPool == null) {
        // Remember that we issued this HttpRequest for later
        currentHttpRequest = request;
        unansweredRequests.add(
            new PendingRequest(getClientConnection(), request, filters, requestId));
      }

      // For pooled connections, register pending request to support HTTP pipelining
      if (connectionPool != null && channel != null) {
        ClientToProxyConnection clientConn = getClientConnection();
        if (clientConn != null) {
          connectionPool.registerPendingRequest(channel, clientConn, request, filters, requestId);
          // Only when no response is in progress: markResponseComplete clears the field with a
          // compare-and-set and then looks for this pending request again, so a request registered
          // while the previous response completes is never lost (#858).
          CURRENT_HTTP_REQUEST.compareAndSet(this, null, request);
        }
      }
    }
    return doWrite(msg);
  }

  @Override
  protected ChannelFuture writeHttp(HttpObject httpObject) {
    if (chainedProxy != null) {
      chainedProxy.filterRequest(httpObject);
    }
    return super.writeHttp(httpObject);
  }

  /* *************************************************************************
   * Lifecycle
   **************************************************************************/

  private static boolean isConnectNegotiation(ConnectionState state) {
    return state == NEGOTIATING_CONNECT || state == AWAITING_CONNECT_OK;
  }

  /**
   * The filters of the request that started the connection flow. Another client may have borrowed
   * the connection while it was connecting, which replaces {@link #currentFilters}.
   */
  private HttpFilters flowFilters() {
    HttpFilters filters = initialRequestFilters;
    if (filters == null) {
      filters = flowOwnerFilters;
    }
    return filters != null ? filters : currentFilters;
  }

  @Override
  protected void become(ConnectionState newState) {
    // Report connection status to HttpFilters
    ConnectionState oldState = getCurrentState();
    boolean wasConnecting = oldState != null && oldState.isPartOfConnectionFlow();
    if (oldState == DISCONNECTED && newState == CONNECTING) {
      currentFilters.proxyToServerConnectionStarted();
    } else if (oldState == CONNECTING && newState == HANDSHAKING) {
      currentFilters.proxyToServerConnectionSSLHandshakeStarted();
    } else if (wasConnecting && newState == AWAITING_INITIAL) {
      // The last step of a flow may be CONNECTING, HANDSHAKING, NEGOTIATING_CONNECT or
      // AWAITING_CONNECT_OK (CONNECT through a chained proxy), so any flow state counts.
      HttpFilters filters = flowFilters();
      HttpRequest flowRequest = initialRequest;
      if (isConnectNegotiation(oldState)
          || (flowRequest != null && ProxyUtils.isCONNECT(flowRequest))) {
        // The client may already have been told the tunnel is up (for MITM before the handshake):
        // a throwing filter must not break the connection.
        try {
          filters.proxyToServerConnectionSucceeded(ctx);
        } catch (Exception e) {
          LOG.error("Filter failed in proxyToServerConnectionSucceeded", e);
        }
      } else {
        filters.proxyToServerConnectionSucceeded(ctx);
      }
    } else if (wasConnecting && newState == DISCONNECTED) {
      HttpFilters filters = flowFilters();
      if (isConnectNegotiation(oldState)) {
        // Teardown must not depend on the filter returning normally.
        try {
          filters.proxyToServerConnectionFailed();
        } catch (Exception e) {
          LOG.error("Filter failed in proxyToServerConnectionFailed", e);
        }
      } else {
        filters.proxyToServerConnectionFailed();
      }
    } else if (getCurrentState() == AWAITING_CHUNK && newState != AWAITING_CHUNK) {
      if (readingInterimResponse) {
        readingInterimResponse = false;
      } else {
        answeredFilters.serverToProxyResponseReceived();
        markResponseComplete();
      }
    }

    super.become(newState);
  }

  @Override
  protected void becameSaturated() {
    super.becameSaturated();
    recordConnectionSaturated();
    getClientConnection().serverBecameSaturated(this);
  }

  @Override
  protected void becameWritable() {
    super.becameWritable();
    recordConnectionWritable();
    getClientConnection().serverBecameWriteable(this);
  }

  @Override
  protected void timedOut() {
    if (isConnecting() && connectionFlow != null) {
      // The server (e.g. a chained proxy that never answers CONNECT) stalled in the middle of the
      // connection flow. Fail the flow instead of just closing the channel: that resumes reading
      // from the client, tries the next chained proxy (or a direct connection), and otherwise
      // responds 502 to the client. Merely disconnecting would leave the client channel with
      // auto-read disabled forever, so its close would never be noticed (CLOSE_WAIT leak, #6).
      recordConnectionTimedOut();
      connectionFlow.fail(
          new ConnectTimeoutException(
              "Idle timeout while connecting to "
                  + remoteAddress
                  + " in state "
                  + getCurrentState()));
      return;
    }
    recordConnectionTimedOut();
    Channel ch = channel;
    if (currentHttpRequest == null || ch == null) {
      super.timedOut();
      return;
    }
    // disconnected() tells the client. Not here: a client that gets the 504 may send its next
    // request at once, and that request must not be written to this closing connection, nor be
    // answered with a 502 for its close.
    closingAfterResponseTimeout = true;
    // Unlike disconnect(), don't wait for pending writes: if the server has stopped reading, they
    // never finish, and the client would never get its 504.
    ch.close();
  }

  @Override
  protected void disconnected() {
    // Capture this before super.disconnected() moves us to DISCONNECTED.
    boolean wasConnecting = isConnecting();
    // A request was written to the server but its response never completed: the server closed the
    // connection without answering (e.g. a chained proxy rejecting our TLS 1.3 client certificate
    // only after the handshake had already completed on our side), or in the middle of the
    // response. Capture who is waiting for that response before super.disconnected() clears it.
    boolean responseIncomplete = !wasConnecting && currentHttpRequest != null;
    boolean responseStarted = is(AWAITING_CHUNK);
    boolean responseTimedOut = closingAfterResponseTimeout;
    closingAfterResponseTimeout = false;
    ClientToProxyConnection waitingClient = getClientConnection();
    // None of the requests still waiting will be answered on this channel; a non-pooled connection
    // can reconnect and must not pair the next channel's responses with them.
    unansweredRequests.clear();
    super.disconnected();
    recordServerDisconnected();
    if (chainedProxy != null) {
      // Let the ChainedProxy know that we disconnected
      try {
        chainedProxy.disconnected();
      } catch (Exception e) {
        LOG.error("Unable to record connectionFailed", e);
      }
    }
    // Remove from pool if this connection was managed by a pool
    if (connectionPool != null) {
      connectionPool.removeConnection(this);
      if (channel != null) {
        connectionPool.drainPendingRequests(channel);
      }
    }
    if (responseIncomplete && waitingClient != null) {
      // Before serverDisconnected(): for MITM it closes the client, and the 502 or 504 must go out
      // first. Report either the timeout or the close, never both: the second report could hit the
      // client's next request.
      if (responseTimedOut && !responseStarted) {
        waitingClient.timedOut(this);
      } else {
        waitingClient.serverClosedBeforeResponseCompleted(this, responseStarted);
      }
    }
    // While connecting, the connection flow reports the failure to the client below (retry or
    // 502), and serverConnectionSucceeded() never ran, so there is no connected server to count
    // down. Notifying here would disconnect a client that is already MITMing before the flow can
    // do either (#866).
    ClientToProxyConnection clientConn = getClientConnection();
    if (clientConn != null && !wasConnecting) {
      clientConn.serverDisconnected(this);
    }
    if (wasConnecting) {
      // The flow never completed. Let it decide what happens next instead of draining here: a retry
      // (the next chained proxy, a direct connection, or a second attempt without SNI or TLS) must
      // keep the writes queued while connecting, otherwise the retried request is truncated. If the
      // flow gives up, connectionFailedUnrecoverably() drains them for us.
      //
      // This path is reachable even when the flow itself closed the channel: ConnectionFlow.fail()
      // closes first and only runs resetConnectionForRetry() (which removes this handler) from the
      // close listener, so a channelInactive delivered before that removal arrives here with the
      // flow still pending. ConnectionFlow.fail() is idempotent, so reporting the close is safe
      // when the flow has already reported a failure of its own.
      //
      // Run this after this connection's own teardown above: a retry installs a new channel and
      // context, and the rest of this method must not observe them.
      ConnectionFlow flow = connectionFlow;
      if (flow != null) {
        flow.fail(new IOException("Upstream connection closed before it was established"));
      } else {
        // No flow was ever started, so nothing will flush or fail these writes.
        failPendingWrites(new Exception("Upstream connection closed before it was established"));
      }
    }
  }

  @Override
  protected void exceptionCaught(Throwable cause) {
    // Bind this notification to the attempt that was current when it arrived. A chained-proxy or
    // SSL retry can run synchronously from fail() and install a replacement ConnectionFlow; the
    // finally block must not settle or report against that replacement.
    ConnectionFlow attempt = connectionFlow;
    try {
      if (!is(DISCONNECTED)) {
        recordConnectionExceptionCaught(cause);
      }
      if (cause instanceof ProxyConnectException) {
        LOG.info(
            "A ProxyConnectException occurred on ProxyToServerConnection: " + cause.getMessage());
        if (attempt != null) {
          attempt.fail(cause);
        }
      } else if (cause instanceof IOException) {
        // IOExceptions are expected errors, for example when a server drops the connection. rather
        // than flood
        // the logs with stack traces for these expected exceptions, log the message at the INFO
        // level and the
        // stack trace at the DEBUG level.
        LOG.info("An IOException occurred on ProxyToServerConnection: " + cause.getMessage());
        LOG.debug("An IOException occurred on ProxyToServerConnection", cause);
      } else if (cause instanceof RejectedExecutionException) {
        LOG.info(
            "An executor rejected a read or write operation on the ProxyToServerConnection (this is normal if the proxy is shutting down). Message: "
                + cause.getMessage());
        LOG.debug("A RejectedExecutionException occurred on ProxyToServerConnection", cause);
      } else {
        LOG.error("Caught an exception on ProxyToServerConnection", cause);
      }
    } finally {
      if (!is(DISCONNECTED)) {
        if (isConnecting() && attempt != null) {
          // The flow owns reporting for a connecting attempt: it claims the attempt's single
          // settlement and notifies the client that started the flow, which is not necessarily the
          // current client when a pooled connection was borrowed during setup. A second
          // notification for the same attempt (the socket read and the SslHandler can both report
          // the same close, and the in-flight step's own future can fail too) is ignored, so the
          // client's read gate is released once and a retry is not aborted by a stale report.
          attempt.fail(cause);
        } else {
          // Capture the state before disconnecting: serverConnectionFailed reports it as the state
          // before the failure, and disconnecting moves us to DISCONNECTED.
          ConnectionState lastStateBeforeFailure = getCurrentState();
          // A request awaiting its response is answered once the channel closes, by
          // ClientToProxyConnection#serverClosedBeforeResponseCompleted (502, or closing the
          // client if the response was cut off). Reporting it here as a connection failure would
          // pre-empt that and leave the client waiting.
          boolean answeredOnClose = !isConnecting() && currentHttpRequest != null;
          LOG.info("Disconnecting open connection to server");
          disconnect();
          if (!answeredOnClose) {
            getClientConnection().serverConnectionFailed(this, lastStateBeforeFailure, cause);
          }
        }
      }
    }
    // This can happen if we couldn't make the initial connection due
    // to something like an unresolved address, for example, or a timeout.
    // There will not be any requests written on an unopened
    // connection, so there should not be any further action to take here.
  }

  /* *************************************************************************
   * State Management
   **************************************************************************/
  public TransportProtocol getTransportProtocol() {
    return transportProtocol;
  }

  public ChainedProxyType getChainedProxyType() {
    return chainedProxyType;
  }

  public InetSocketAddress getRemoteAddress() {
    return remoteAddress;
  }

  @Override
  protected String getLogTarget() {
    return serverHostAndPort;
  }

  @Override
  protected String getLogSide() {
    return "upstream";
  }

  public String getServerHostAndPort() {
    return serverHostAndPort;
  }

  public boolean hasUpstreamChainedProxy() {
    return getChainedProxyAddress() != null;
  }

  @Nullable
  public InetSocketAddress getChainedProxyAddress() {
    return chainedProxy == null ? null : chainedProxy.getChainedProxyAddress();
  }

  @Nullable
  public ChainedProxy getChainedProxy() {
    return chainedProxy;
  }

  @Nullable
  public HttpRequest getInitialRequest() {
    return initialRequest;
  }

  @Override
  protected HttpFilters getHttpFiltersFromProxyServer(HttpRequest httpRequest) {
    return currentFilters;
  }

  /* *************************************************************************
   * Private Implementation
   **************************************************************************/

  /**
   * Keeps track of the current HttpResponse so that we can associate its headers with future
   * related chunks for this same transfer.
   */
  private void rememberCurrentResponse(HttpResponse response) {
    LOG.debug("Remembering the current response.");
    // We need to make a copy here because the response will be
    // modified in various ways before we need to do things like
    // analyze response headers for whether to close the
    // connection (which may not happen for a while for large, chunked
    // responses, for example).
    currentHttpResponse = ProxyUtils.copyMutableResponseFields(response);
  }

  /** Respond to the client with the given {@link HttpObject}. */
  private void respondWith(HttpObject httpObject) {
    // Use the current client connection if set (for pooled connections),
    // otherwise use the direct reference
    ClientToProxyConnection targetClientConnection = getClientConnection();

    if (targetClientConnection == null) {
      LOG.warn("No client connection available to respond to");
      return;
    }

    targetClientConnection.respond(
        this, answeredFilters, answeredRequest, currentHttpResponse, httpObject, answeredRequestId);
  }

  /**
   * Sets the client connection that is making the current request. Used for pooled connections to
   * track which client to send the response to.
   */
  void setCurrentClientConnectionForRequest(@Nullable ClientToProxyConnection clientConnection) {
    this.currentClientConnectionForRequest = clientConnection;
  }

  void setRemoteAddress(InetSocketAddress remoteAddress) {
    this.remoteAddress = remoteAddress;
  }

  void releaseToPool() {
    this.currentClientConnectionForRequest = null;
    this.currentHttpResponse = null;
    this.answeredRequest = null;
    this.answeredFilters = HttpFiltersAdapter.NOOP_FILTER;
    this.answeredRequestId = null;
    if (connectionPool != null) {
      this.currentHttpRequest = null;
      connectionPool.releaseConnection(this);
    }
  }

  void markResponseComplete() {
    this.currentClientConnectionForRequest = null;
    this.currentHttpResponse = null;
    HttpRequest completed = answeredRequest;
    answeredRequest = null;
    answeredFilters = HttpFiltersAdapter.NOOP_FILTER;
    answeredRequestId = null;
    if (connectionPool != null) {
      // Only peek: readHTTPInitial takes the next pending request off the queue when its response
      // arrives. Taking it here as well would pair each later response with the request after it.
      if (switchToNextPendingRequest()) {
        return;
      }
      // The client can register its next request on its own event loop at any time. Clear the
      // request only if it is still the one just answered, then look for a pending request again,
      // so that one registered in between is neither left without a current request nor handed
      // to the pool along with this connection (#858).
      CURRENT_HTTP_REQUEST.compareAndSet(this, completed, null);
      if (switchToNextPendingRequest()) {
        return;
      }
      // MITM pooled connections stay attached to the client session and are not released
      // to pool after individual HTTP responses. They are released when the client disconnects.
      if (!mitmPooled) {
        connectionPool.releaseConnection(this);
      }
    } else {
      CURRENT_HTTP_REQUEST.compareAndSet(this, completed, null);
    }
  }

  /**
   * Makes the oldest request still waiting for its response on this connection the current one, if
   * there is one.
   */
  private boolean switchToNextPendingRequest() {
    if (channel == null) {
      return false;
    }
    PendingRequest nextPending = connectionPool.peekPendingRequest(channel);
    if (nextPending == null) {
      return false;
    }
    this.currentClientConnectionForRequest = nextPending.getClientConnection();
    this.currentHttpRequest = nextPending.getRequest();
    this.currentFilters = nextPending.getFilters();
    return true;
  }

  /**
   * Configures the connection to the upstream server and begins the {@link ConnectionFlow}.
   *
   * @param initialRequest the current HTTP request being handled
   */
  private void connectAndWrite(HttpRequest initialRequest) {
    LOG.debug("Starting new connection to: {}", remoteAddress);

    // Remember our initial request so that we can write it after connecting. Its filters were
    // captured when the request was first written (see write()); a retry calls this method again
    // with the same request and must not re-capture them.
    this.initialRequest = initialRequest;
    initializeConnectionFlow();
    connectionFlow.start();
  }

  /**
   * This method initializes our {@link ConnectionFlow} based on however this connection has been
   * configured. If the {@link #disableSni} value is true, this method will not pass peer
   * information to the MitmManager when handling CONNECTs. Package-private so tests can check the
   * flow without connecting.
   */
  void initializeConnectionFlow() {
    boolean isReused = channel != null && channel.isActive();

    if (isReused) {
      LOG.debug("Reusing existing connection for CONNECT, skipping TCP/TLS setup");
      connectionFlow = new ConnectionFlow(getClientConnection(), this, connectLock);
    } else {
      connectionFlow =
          new ConnectionFlow(getClientConnection(), this, connectLock).then(ConnectChannel);
      // A retry (e.g. without SSL) decides again below.
      mitmEncrypted = false;
    }

    boolean sendProxyProtocol = proxyServer.isSendProxyProtocol();
    boolean chained = hasUpstreamChainedProxy();
    boolean chainedSocks =
        chained
            && (chainedProxyType == ChainedProxyType.SOCKS4
                || chainedProxyType == ChainedProxyType.SOCKS5);
    boolean chainedHttp = chained && chainedProxyType == ChainedProxyType.HTTP;
    boolean isConnect = ProxyUtils.isCONNECT(initialRequest);

    // Where to write the PROXY header so it reaches the final server:
    //  - Direct: first, right after connecting (peer is the final server).
    //  - HTTP CONNECT chain: tunnelled after the CONNECT handshake (see the CONNECT block below);
    //    the intermediate sees a plain CONNECT.
    //  - SOCKS chain: skipped (warning).
    //  - Non-CONNECT HTTP chain: skipped (warning) - no tunnel to the final server.
    boolean sendProxyHeaderFirst = sendProxyProtocol && !chained;
    boolean tunnelProxyHeaderThroughConnect = sendProxyProtocol && chainedHttp && isConnect;

    if (sendProxyProtocol && chainedSocks) {
      LOG.warn(
          "PROXY protocol is not compatible with SOCKS upstream proxies ({}). Skipping PROXY header.",
          chainedProxyType);
    } else if (sendProxyProtocol && chainedHttp && !isConnect) {
      LOG.warn(
          "PROXY protocol cannot be forwarded through a non-CONNECT HTTP chained proxy. "
              + "Skipping PROXY header.");
    }

    if (sendProxyHeaderFirst && !isReused) {
      connectionFlow.then(SendProxyProtocolHeader);
    }

    if (chained && !isReused) {
      if (chainedProxy.requiresEncryption()) {
        connectionFlow.then(serverConnection.EncryptChannel(newChainedProxySslEngine()));
      }
      switch (chainedProxyType) {
        case SOCKS4:
          connectionFlow.then(SOCKS4CONNECTWithChainedProxy);
          break;
        case SOCKS5:
          connectionFlow.then(SOCKS5InitialRequest);
          break;
        default:
          break;
      }
    }

    if (isConnect) {
      // If we're chaining to an upstream HTTP proxy, forward the CONNECT request.
      // Do not chain the CONNECT request for SOCKS proxies.
      if (chainedHttp && !isReused) {
        connectionFlow.then(serverConnection.HTTPCONNECTWithChainedProxy);
      }

      // Write the PROXY header into the established tunnel (first bytes to the final server),
      // before
      // StartTunneling/EncryptChannel remove the HAProxyMessageEncoder.
      if (tunnelProxyHeaderThroughConnect && !isReused) {
        connectionFlow.then(SendProxyProtocolHeader);
      }

      MitmManager mitmManager = proxyServer.getMitmManager();
      boolean isMitmEnabled = currentFilters.proxyToServerAllowMitm() && mitmManager != null;

      if (isMitmEnabled && connectionPool != null) {
        if (proxyServer.isPoolPerRequestInMitm()) {
          releaseToPoolOnConnectComplete = true;
        } else {
          setMitmPooled(true);
        }
      }

      if (isMitmEnabled) {
        // Check if we should skip SSL (e.g., after a retry for non-SSL server)
        if (!disableSslForNonTls && !isReused) {
          connectionFlow.then(serverConnection.EncryptChannel(newMitmServerSslEngine()));
          mitmEncrypted = true;
        }

        if (!disableSslForNonTls) {
          connectionFlow
              .then(getClientConnection().RespondCONNECTSuccessful)
              .then(serverConnection.MitmEncryptClientChannel);
        } else {
          // For non-SSL servers, just respond CONNECT successful without MITM encryption.
          // TODO: if the client then speaks TLS, nothing handles it and the HTTP decoder will fail.
          connectionFlow.then(getClientConnection().RespondCONNECTSuccessful);
        }
      } else {
        if (isReused) {
          connectionFlow.then(getClientConnection().RespondCONNECTSuccessful);
        } else {
          connectionFlow
              .then(serverConnection.StartTunneling)
              .then(getClientConnection().RespondCONNECTSuccessful)
              .then(getClientConnection().StartTunneling);
        }
      }
    } else if (isForMitmdRequest()) {
      // A request the client sent inside its MITM'd CONNECT, on a new connection: with per-request
      // MITM pooling, when no idle connection to the CONNECT target is in the pool (#866). It must
      // reach the server over TLS, like the requests on the connection the CONNECT set up.
      if (chainedHttp) {
        // Reaching the server over TLS through an HTTP proxy takes a CONNECT, which only the
        // CONNECT flow sends. Fail instead of sending the request in cleartext.
        connectionFlow.then(FailMitmdRequestThroughChainedHttpProxy);
      } else {
        connectionFlow.then(serverConnection.EncryptChannel(newMitmServerSslEngine()));
        mitmEncrypted = true;
      }
    }
  }

  /**
   * Whether this connection carries requests that the client sent inside a MITM'd {@code CONNECT},
   * rather than the {@code CONNECT} itself or plain HTTP requests.
   */
  private boolean isForMitmdRequest() {
    HttpRequest request = initialRequest;
    ClientToProxyConnection client = getClientConnection();
    return request != null
        && !ProxyUtils.isCONNECT(request)
        && proxyServer.getMitmManager() != null
        && client != null
        && client.isMitming();
  }

  /**
   * Whether this connection was set up to talk TLS to the server as the MITM, so it can carry
   * requests the client sent inside a MITM'd {@code CONNECT}.
   */
  boolean isMitmEncrypted() {
    return mitmEncrypted;
  }

  private SSLEngine newMitmServerSslEngine() {
    MitmManager mitmManager = requireNonNull(proxyServer.getMitmManager());
    // SNI may be disabled for this request due to a previous failed attempt to connect to the
    // server with SNI enabled.
    if (disableSni) {
      return mitmManager.serverSslEngine();
    }
    // When chaining, remoteAddress is the chained proxy's address, so use serverHostAndPort, which
    // is the end server's address.
    HostAndPort parsedHostAndPort = HostAndPort.fromString(serverHostAndPort);
    return mitmManager.serverSslEngine(parsedHostAndPort.getHost(), parsedHostAndPort.getPort());
  }

  private final ConnectionFlowStep<HttpResponse> FailMitmdRequestThroughChainedHttpProxy =
      new ConnectionFlowStep<>(this, CONNECTING) {
        @Override
        protected Future<?> execute() {
          return channel.newFailedFuture(
              new IOException(
                  "Cannot open a new connection for a MITM'd request through an HTTP chained proxy"
                      + " without a CONNECT: "
                      + serverHostAndPort));
        }
      };

  SSLEngine newChainedProxySslEngine() {
    if (remoteAddress != null) {
      SSLEngine peerAwareSslEngine =
          chainedProxy.newSslEngine(remoteAddress.getHostString(), remoteAddress.getPort());
      if (peerAwareSslEngine != null) {
        return peerAwareSslEngine;
      }
    }

    return chainedProxy.newSslEngine();
  }

  final ConnectionFlowStep<HttpResponse> SendProxyProtocolHeader =
      new ConnectionFlowStep<>(this, CONNECTING) {
        @Override
        protected Future<?> execute() {
          HAProxyMessage haProxyMessage = clientConnection.getHaProxyMessage();
          ProxyProtocolMessage proxyProtocolMessage;
          if (haProxyMessage != null) {
            proxyProtocolMessage = new ProxyProtocolMessage(haProxyMessage);
          } else {
            InetSocketAddress clientAddr = clientConnection.getClientAddress();
            if (clientAddr == null
                || clientAddr.getAddress() == null
                || remoteAddress == null
                || remoteAddress.getAddress() == null) {
              LOG.warn("Cannot send PROXY protocol header: addresses not available");
              return channel.newSucceededFuture();
            }
            java.net.InetAddress clientInet = clientAddr.getAddress();
            java.net.InetAddress serverInet = remoteAddress.getAddress();
            boolean clientIsV6 = clientInet instanceof java.net.Inet6Address;
            boolean serverIsV6 = serverInet instanceof java.net.Inet6Address;
            HAProxyProxiedProtocol protocol;
            if (clientIsV6 && serverIsV6) {
              protocol = HAProxyProxiedProtocol.TCP6;
            } else if (!clientIsV6 && !serverIsV6) {
              protocol = HAProxyProxiedProtocol.TCP4;
            } else {
              LOG.warn(
                  "Cannot send PROXY protocol header: mixed address families (client={}, server={})",
                  clientInet.getClass().getSimpleName(),
                  serverInet.getClass().getSimpleName());
              return channel.newSucceededFuture();
            }
            proxyProtocolMessage =
                new ProxyProtocolMessage(
                    HAProxyProtocolVersion.V1,
                    HAProxyCommand.PROXY,
                    protocol,
                    clientAddr.getAddress().getHostAddress(),
                    remoteAddress.getAddress().getHostAddress(),
                    clientAddr.getPort(),
                    remoteAddress.getPort());
          }
          return writeToChannel(proxyProtocolMessage);
        }
      };

  private void addFirstOrReplaceHandler(String name, ChannelHandler handler) {
    if (channel.pipeline().context(name) != null) {
      channel.pipeline().replace(name, name, handler);
    } else {
      channel.pipeline().addFirst(name, handler);
    }
  }

  private void removeHandlerIfPresent(String name) {
    removeHandlerIfPresent(channel.pipeline(), name);
  }

  /** Opens the socket connection. */
  private final ConnectionFlowStep<HttpResponse> ConnectChannel =
      new ConnectionFlowStep<>(this, CONNECTING) {
        @Override
        boolean shouldExecuteOnEventLoop() {
          return false;
        }

        @Override
        protected Future<?> execute() {
          Bootstrap cb =
              new Bootstrap()
                  .group(proxyServer.getProxyToServerWorkerFor(transportProtocol))
                  .resolver(remoteAddressResolver);

          switch (transportProtocol) {
            case TCP:
              LOG.debug("Connecting to server with TCP");
              cb.channelFactory(NioSocketChannel::new);
              break;
            default:
              throw new UnknownTransportProtocolException(transportProtocol);
          }

          cb.handler(
              new ChannelInitializer<>() {
                protected void initChannel(Channel ch) {
                  initChannelPipeline(ch.pipeline());
                }
              });
          cb.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, proxyServer.getConnectTimeout());

          if (localAddress != null) {
            return cb.connect(remoteAddress, localAddress);
          } else {
            return cb.connect(remoteAddress);
          }
        }
      };

  /** Writes the HTTP CONNECT to the server and waits for a 200 response. */
  private final ConnectionFlowStep<HttpResponse> HTTPCONNECTWithChainedProxy =
      new ConnectionFlowStep<>(this, AWAITING_CONNECT_OK) {
        protected Future<?> execute() {
          LOG.debug("Handling CONNECT request through Chained Proxy");
          chainedProxy.filterRequest(initialRequest);
          MitmManager mitmManager = proxyServer.getMitmManager();
          boolean isMitmEnabled = currentFilters.proxyToServerAllowMitm() && mitmManager != null;
          /*
           * We ignore the LastHttpContent which we read from the client
           * connection when we are negotiating connect (see readHttp()
           * in ProxyConnection). This cannot be ignored while we are
           * doing MITM + Chained Proxy because the HttpRequestEncoder
           * of the ProxyToServerConnection will be in an invalid state
           * when the next request is written. Writing the EmptyLastContent
           * resets its state.
           */
          // Writing a ref-counted request (a FullHttpRequest, when an HttpObjectAggregator is in
          // the pipeline) to the channel releases it. The connection still owns the request, e.g.
          // for MitmEncryptClientChannel and resetInitialRequest(), so write a retained reference.
          ReferenceCountUtil.retain(initialRequest);
          if (isMitmEnabled) {
            ChannelFuture future = writeToChannel(initialRequest);
            future.addListener(
                (ChannelFutureListener)
                    arg0 -> {
                      if (arg0.isSuccess()) {
                        writeToChannel(LastHttpContent.EMPTY_LAST_CONTENT);
                      }
                    });
            return future;
          } else {
            return writeToChannel(initialRequest);
          }
        }

        void onSuccess(ConnectionFlow flow) {
          // Do nothing, since we want to wait for the CONNECT response to
          // come back
        }

        void read(ConnectionFlow flow, Object msg) {
          // Here we're handling the response from a chained proxy to our
          // earlier CONNECT request
          if (msg instanceof HttpResponse) {
            HttpResponse httpResponse = (HttpResponse) msg;
            int statusCode = httpResponse.status().code();
            if (httpResponse.decoderResult().isFailure()) {
              // The response could not be parsed properly, even if its status line looks like 2xx
              // The decoder exception can echo peer-supplied text, so keep it out of the failure
              // reported to callbacks and the INFO log; it is available at debug level only.
              LOG.debug(
                  "Malformed CONNECT response from chained proxy",
                  httpResponse.decoderResult().cause());
              flow.fail(new IOException("Chained proxy sent a malformed response to CONNECT"));
            } else if (statusCode >= 200 && statusCode <= 299) {
              flow.advance();
            } else {
              // Report only the numeric status: the reason phrase is peer-supplied text
              flow.fail(
                  new IOException("Chained proxy rejected CONNECT with status " + statusCode));
            }
          } else {
            flow.fail(
                new IOException(
                    "Unexpected response to CONNECT from chained proxy: " + msg.getClass()));
          }
        }
      };

  /** Establishes a SOCKS4 connection. */
  private final ConnectionFlowStep<HttpResponse> SOCKS4CONNECTWithChainedProxy =
      new ConnectionFlowStep<>(this, AWAITING_CONNECT_OK) {

        @Override
        protected Future<?> execute() {
          InetSocketAddress destinationAddress;
          try {
            destinationAddress = addressFor(serverHostAndPort, proxyServer);
          } catch (UnknownHostException e) {
            return channel.newFailedFuture(e);
          }

          DefaultSocks4CommandRequest connectRequest =
              new DefaultSocks4CommandRequest(
                  Socks4CommandType.CONNECT,
                  destinationAddress.getHostString(),
                  destinationAddress.getPort());

          addFirstOrReplaceHandler(SOCKS_ENCODER_NAME, Socks4ClientEncoder.INSTANCE);
          addFirstOrReplaceHandler(SOCKS_DECODER_NAME, new Socks4ClientDecoder());
          return writeToChannel(connectRequest);
        }

        @Override
        void read(ConnectionFlow flow, Object msg) {
          removeHandlerIfPresent(SOCKS_ENCODER_NAME);
          removeHandlerIfPresent(SOCKS_DECODER_NAME);
          if (msg instanceof Socks4CommandResponse) {
            Socks4CommandStatus status = ((Socks4CommandResponse) msg).status();
            if (status == Socks4CommandStatus.SUCCESS) {
              flow.advance();
              return;
            }
            flow.fail(new IOException("SOCKS4 proxy rejected CONNECT with status " + status));
            return;
          }
          flow.fail(unexpectedSocksMessage("SOCKS4", msg));
        }

        @Override
        void onSuccess(ConnectionFlow flow) {
          // Do not advance the flow until the SOCKS response has been parsed
        }
      };

  private static IOException unexpectedSocksMessage(String protocol, Object msg) {
    return new IOException(
        "Unexpected response from " + protocol + " proxy: " + msg.getClass().getSimpleName());
  }

  /** Initiates a SOCKS5 connection. */
  private final ConnectionFlowStep<HttpResponse> SOCKS5InitialRequest =
      new ConnectionFlowStep<>(this, AWAITING_CONNECT_OK) {

        @Override
        protected Future<?> execute() {
          List<Socks5AuthMethod> authMethods = new ArrayList<>(2);
          authMethods.add(Socks5AuthMethod.NO_AUTH);
          if ((username != null) || (password != null)) {
            authMethods.add(Socks5AuthMethod.PASSWORD);
          }
          DefaultSocks5InitialRequest initialRequest = new DefaultSocks5InitialRequest(authMethods);

          addFirstOrReplaceHandler(SOCKS_ENCODER_NAME, Socks5ClientEncoder.DEFAULT);
          addFirstOrReplaceHandler(SOCKS_DECODER_NAME, new Socks5InitialResponseDecoder());
          return writeToChannel(initialRequest);
        }

        @Override
        void read(ConnectionFlow flow, Object msg) {
          if (msg instanceof Socks5InitialResponse) {
            Socks5AuthMethod selectedAuthMethod = ((Socks5InitialResponse) msg).authMethod();

            final boolean authSuccess;
            if (selectedAuthMethod == Socks5AuthMethod.NO_AUTH) {
              // Immediately proceed to SOCKS CONNECT
              flow.first(SOCKS5CONNECTRequestWithChainedProxy);
              authSuccess = true;
            } else if (selectedAuthMethod == Socks5AuthMethod.PASSWORD) {
              // Insert a password negotiation step:
              flow.first(SOCKS5SendPasswordCredentials);
              authSuccess = true;
            } else {
              // Server returned Socks5AuthMethod.UNACCEPTED or a method we do not support
              authSuccess = false;
            }

            if (authSuccess) {
              flow.advance();
              return;
            }
            flow.fail(
                new IOException(
                    "SOCKS5 proxy selected unacceptable auth method " + selectedAuthMethod));
            return;
          }
          flow.fail(unexpectedSocksMessage("SOCKS5", msg));
        }

        @Override
        void onSuccess(ConnectionFlow flow) {
          // Do not advance the flow until the SOCKS response has been parsed
        }
      };

  /** Sends SOCKS5 password credentials after {@link #SOCKS5InitialRequest} has completed. */
  private final ConnectionFlowStep<HttpResponse> SOCKS5SendPasswordCredentials =
      new ConnectionFlowStep<>(this, AWAITING_CONNECT_OK) {

        @Override
        protected Future<?> execute() {
          DefaultSocks5PasswordAuthRequest authRequest =
              new DefaultSocks5PasswordAuthRequest(
                  username != null ? username : "", password != null ? password : "");

          addFirstOrReplaceHandler(SOCKS_DECODER_NAME, new Socks5PasswordAuthResponseDecoder());
          return writeToChannel(authRequest);
        }

        @Override
        void read(ConnectionFlow flow, Object msg) {
          if (msg instanceof Socks5PasswordAuthResponse) {
            Socks5PasswordAuthStatus status = ((Socks5PasswordAuthResponse) msg).status();
            if (status == Socks5PasswordAuthStatus.SUCCESS) {
              flow.first(SOCKS5CONNECTRequestWithChainedProxy);
              flow.advance();
              return;
            }
            flow.fail(new IOException("SOCKS5 proxy rejected password authentication: " + status));
            return;
          }
          flow.fail(unexpectedSocksMessage("SOCKS5", msg));
        }

        @Override
        void onSuccess(ConnectionFlow flow) {
          // Do not advance the flow until the SOCKS response has been parsed
        }
      };

  /**
   * Establishes a SOCKS5 connection after {@link #SOCKS5InitialRequest} and (optionally) {@link
   * #SOCKS5SendPasswordCredentials} have completed.
   */
  private final ConnectionFlowStep<HttpResponse> SOCKS5CONNECTRequestWithChainedProxy =
      new ConnectionFlowStep<>(this, AWAITING_CONNECT_OK) {

        @Override
        protected Future<?> execute() {
          InetSocketAddress destinationAddress = unresolvedAddressFor(serverHostAndPort);
          DefaultSocks5CommandRequest connectRequest =
              new DefaultSocks5CommandRequest(
                  Socks5CommandType.CONNECT,
                  Socks5AddressType.DOMAIN,
                  destinationAddress.getHostString(),
                  destinationAddress.getPort());

          addFirstOrReplaceHandler(SOCKS_DECODER_NAME, new Socks5CommandResponseDecoder());
          return writeToChannel(connectRequest);
        }

        @Override
        void read(ConnectionFlow flow, Object msg) {
          removeHandlerIfPresent(SOCKS_ENCODER_NAME);
          removeHandlerIfPresent(SOCKS_DECODER_NAME);
          if (msg instanceof Socks5CommandResponse) {
            Socks5CommandStatus status = ((Socks5CommandResponse) msg).status();
            if (status == Socks5CommandStatus.SUCCESS) {
              flow.advance();
              return;
            }
            flow.fail(new IOException("SOCKS5 proxy rejected CONNECT with status " + status));
            return;
          }
          flow.fail(unexpectedSocksMessage("SOCKS5", msg));
        }

        @Override
        void onSuccess(ConnectionFlow flow) {
          // Do not advance the flow until the SOCKS response has been parsed
        }
      };

  /**
   * Encrypts the client channel based on our server {@link SSLSession}.
   *
   * <p>This does not wait for the handshake to finish so that we can go on and respond to the
   * CONNECT request.
   */
  private final ConnectionFlowStep<HttpResponse> MitmEncryptClientChannel =
      new ConnectionFlowStep<>(this, HANDSHAKING) {
        @Override
        boolean shouldExecuteOnEventLoop() {
          return false;
        }

        @Override
        boolean shouldSuppressInitialRequest() {
          return true;
        }

        @Override
        protected Future<?> execute() {
          HttpRequest connectRequest = initialRequest;
          ClientToProxyConnection clientConnection = getClientConnection();
          // The flow may fail and release the CONNECT request before the client's handshake
          // completes, so hold it until the listener has reported the outcome.
          ReferenceCountUtil.retain(connectRequest);
          Future<Channel> handshake;
          try {
            handshake =
                clientConnection.encrypt(
                    proxyServer
                        .getMitmManager()
                        .clientSslEngineFor(connectRequest, sslEngine.getSession()),
                    false);
          } catch (RuntimeException e) {
            ReferenceCountUtil.release(connectRequest);
            throw e;
          }
          return handshake.addListener(
              future -> {
                try {
                  if (future.isSuccess()) {
                    clientConnection.startMitming(serverHostAndPort);
                  } else {
                    clientConnection.recordClientMitmHandshakeFailed(
                        ProxyToServerConnection.this, connectRequest, future.cause());
                  }
                } finally {
                  ReferenceCountUtil.release(connectRequest);
                }
              });
        }
      };

  /**
   * Called when the connection to the server or upstream chained proxy fails. This method may
   * return true to indicate that the connection should be retried. If returning true, this method
   * must set up the connection itself.
   *
   * @param cause the reason that our attempt to connect failed (can be null)
   * @return true if we are trying to fall back to another connection
   */
  protected boolean connectionFailed(Throwable cause) throws UnknownHostException {
    if (clientGaveUpOnInitialRequest()) {
      LOG.debug("Not retrying the connection: its client gave up on the request", cause);
      resetInitialRequest();
      return false;
    }
    // unlike a browser, java throws an exception when receiving an unrecognized_name TLS warning,
    // even if the server
    // sends back a valid certificate for the expected host. we can retry the connection without SNI
    // to allow the proxy
    // to connect to these misconfigured hosts. we should only retry the connection without SNI if
    // the
    // connection
    // failure happened when SNI was enabled, to prevent never-ending connection attempts due to SNI
    // warnings.
    if (!disableSni && (cause instanceof SSLProtocolException)
        || (cause instanceof SSLHandshakeException)) {
      // unfortunately java does not expose the specific TLS alert number (112), so we have to look
      // for the
      // unrecognized_name string in the exception's message
      if (cause.getMessage() != null && cause.getMessage().contains("unrecognized_name")) {
        LOG.debug(
            "Failed to connect to server due to an unrecognized_name SSL warning. Retrying connection without SNI.");

        // disable SNI, re-setup the connection, and restart the connection flow
        disableSni = true;
        retryConnection();

        return true;
      }
    }

    // If SSL handshake fails with a non-SSL server (like for websockets), retry without SSL.
    // This handles the case described in https://github.com/LittleProxy/LittleProxy/issues/71
    // where CONNECT requests to non-SSL servers (ws://) fail because the proxy tries to use SSL.
    // We detect this by checking for specific error patterns that indicate the server doesn't speak
    // SSL.
    if (shouldRetryWithoutSsl(cause)) {
      LOG.debug(
          "SSL handshake failed with non-SSL server. Retrying connection without SSL. Cause: {}",
          cause.getMessage());

      // Set a flag to skip SSL in the next attempt
      disableSslForNonTls = true;
      retryConnection();

      return true;
    }

    // the connection issue wasn't due to an unrecognized_name error, or the connection attempt
    // failed even after
    // disabling SNI. before falling back to a chained proxy, re-enable SNI.
    disableSni = false;

    if (chainedProxy != null) {
      LOG.info("Connection to upstream server via chained proxy failed", cause);
      // Let the ChainedProxy know that we were unable to connect
      chainedProxy.connectionFailed(cause);
    } else {
      LOG.info("Connection to upstream server failed", cause);
    }

    // attempt to connect using a chained proxy, if available
    chainedProxy = availableChainedProxies.poll();
    if (chainedProxy != null) {
      LOG.info("Retrying connecting using the next available chained proxy");

      retryConnection();
      return true;
    }

    resetInitialRequest();

    // no chained proxy fallback or other retry mechanism available
    return false;
  }

  /**
   * Restarts the connection flow with the initial request. If the retry cannot even be set up (the
   * next hop does not resolve), nobody will release the initial request any more, so do it here.
   */
  private void retryConnection() throws UnknownHostException {
    try {
      resetConnectionForRetry();
    } catch (UnknownHostException e) {
      resetInitialRequest();
      throw e;
    }
    connectAndWrite(initialRequest);
  }

  /**
   * Convenience method to prepare to retry this connection. Closes the connection's channel and
   * sets up the connection again using {@link #setupConnectionParameters()}.
   *
   * @throws UnknownHostException when {@link #setupConnectionParameters()} is unable to resolve the
   *     hostname
   */
  void resetConnectionForRetry() throws UnknownHostException {
    // Clear cached flow context so that setupConnectionParameters() creates a fresh one
    clientConnection.clearFlowContextForServerConnection(this);

    // A pipelined request can replace currentFilters while this connection is still being
    // established (see write(Object, HttpFilters)); every callback of this retry belongs to the
    // request being retried, so resolve and reconnect with the filters captured when it was
    // written. The constructor has captured no request yet and keeps the filters it was built
    // with.
    if (initialRequestFilters != null) {
      currentFilters = initialRequestFilters;
    }

    // Remove ourselves as handler on the old context. A channel that failed to connect may already
    // have been deregistered, which removed every handler: removing it again would throw, and the
    // retry would never start, leaving the client waiting for a response.
    ChannelPipeline oldPipeline = ctx.pipeline();
    if (oldPipeline.context(this) != null) {
      oldPipeline.remove(this);
    }
    ctx.close();
    ctx = null;

    setupConnectionParameters();
  }

  /**
   * Checks if we should retry the connection without SSL. This is used when SSL handshake fails
   * because the server doesn't speak SSL (like for websockets on non-SSL ports).
   *
   * @param cause the cause of the connection failure
   * @return true if we should retry without SSL
   */
  boolean shouldRetryWithoutSsl(@Nullable Throwable cause) {
    if (cause == null) {
      return false;
    }

    // Don't retry if we've already tried without SSL
    if (disableSslForNonTls) {
      return false;
    }

    // A request the client sent inside a MITM'd CONNECT must never go to the server in cleartext.
    if (isForMitmdRequest()) {
      return false;
    }

    // Only retry if this is an SSL handshake failure
    if (!(cause instanceof javax.net.ssl.SSLException)) {
      return false;
    }

    // Check for patterns that indicate the server doesn't speak SSL
    String message = cause.getMessage();
    if (message != null) {
      String lowerMessage = message.toLowerCase(ROOT);
      // "Remote host terminated the handshake" - server doesn't support SSL
      // "end of file" - server closed connection unexpectedly
      // "connection reset" - server doesn't speak SSL
      // "not an SSL/TLS record" - server sent HTTP response to SSL handshake
      return lowerMessage.contains("remote host terminated")
          || lowerMessage.contains("end of file")
          || lowerMessage.contains("connection reset")
          || lowerMessage.contains("not an ssl");
    }

    return false;
  }

  /**
   * Set up our connection parameters based on server address and chained proxies.
   *
   * @throws UnknownHostException when unable to resolve the hostname to an IP address
   */
  private void setupConnectionParameters() throws UnknownHostException {
    if (chainedProxy != null && chainedProxy != ChainedProxyAdapter.FALLBACK_TO_DIRECT_CONNECTION) {
      transportProtocol = chainedProxy.getTransportProtocol();
      chainedProxyType = chainedProxy.getChainedProxyType();
      localAddress = chainedProxy.getLocalAddress();
      remoteAddress = chainedProxy.getChainedProxyAddress();
      remoteAddressResolver = DefaultAddressResolverGroup.INSTANCE;
      username = chainedProxy.getUsername();
      password = chainedProxy.getPassword();
    } else {
      transportProtocol = TransportProtocol.TCP;
      chainedProxyType = ChainedProxyType.HTTP;
      username = null;
      password = null;

      // Report DNS resolution to HttpFilters
      long dnsStartTime = System.currentTimeMillis();
      clientConnection.flowContext().setTimingData("dns_resolution_start_time_ms", dnsStartTime);
      remoteAddress = currentFilters.proxyToServerResolutionStarted(serverHostAndPort);

      // save the hostname and port of the unresolved address in hostAndPort, in case name
      // resolution fails
      String hostAndPort = null;
      try {
        if (remoteAddress == null) {
          hostAndPort = serverHostAndPort;
          remoteAddress = addressFor(serverHostAndPort, proxyServer);
        } else if (remoteAddress.isUnresolved()) {
          // filter returned an unresolved address, so resolve it using the proxy server's resolver
          hostAndPort =
              HostAndPort.fromParts(remoteAddress.getHostName(), remoteAddress.getPort())
                  .toString();
          remoteAddress =
              proxyServer
                  .getServerResolver()
                  .resolve(remoteAddress.getHostName(), remoteAddress.getPort());
        }
      } catch (UnknownHostException e) {
        // unable to resolve the hostname to an IP address. notify the filters of the failure before
        // allowing the
        // exception to bubble up.
        currentFilters.proxyToServerResolutionFailed(hostAndPort);

        throw e;
      }

      currentFilters.proxyToServerResolutionSucceeded(serverHostAndPort, remoteAddress);
      long dnsEndTime = System.currentTimeMillis();
      FlowContext clientFlowContext = clientConnection.flowContext();
      // Only cache server flow context AFTER DNS resolution succeeds
      FullFlowContext serverFlowContext = clientConnection.flowContextForServerConnection(this);
      clientFlowContext.setTimingData("dns_resolution_end_time_ms", dnsEndTime);
      serverFlowContext.setTimingData("dns_resolution_start_time_ms", dnsStartTime);
      serverFlowContext.setTimingData("dns_resolution_end_time_ms", dnsEndTime);
      serverFlowContext.setTimingData("dns_resolution_time_ms", dnsEndTime - dnsStartTime);

      localAddress = proxyServer.getLocalAddress();
    }
  }

  /**
   * Initialize our {@link ChannelPipeline} to connect the upstream server. LittleProxy acts as a
   * client here.
   *
   * <p>A {@link ChannelPipeline} invokes the read (Inbound) handlers in ascending ordering of the
   * list and then the write (Outbound) handlers in descending ordering.
   *
   * <p>Regarding the Javadoc of {@link HttpObjectAggregator} it's needed to have the {@link
   * HttpResponseEncoder} or {@link HttpRequestEncoder} before the {@link HttpObjectAggregator} in
   * the {@link ChannelPipeline}.
   */
  private void initChannelPipeline(ChannelPipeline pipeline) {

    if (trafficHandler != null) {
      pipeline.addLast("global-traffic-shaping", trafficHandler);
    }

    pipeline.addLast("bytesReadMonitor", bytesReadMonitor);
    pipeline.addLast("bytesWrittenMonitor", bytesWrittenMonitor);

    if (proxyServer.isSendProxyProtocol()) {
      pipeline.addLast(HTTP_PROXY_ENCODER_NAME, new HAProxyMessageEncoder());
    }
    pipeline.addLast(HTTP_ENCODER_NAME, new HttpRequestEncoder());
    pipeline.addLast(
        HTTP_DECODER_NAME,
        new HeadAwareHttpResponseDecoder(
            proxyServer.getMaxInitialLineLength(),
            proxyServer.getMaxHeaderSize(),
            proxyServer.getMaxChunkSize()));

    // Enable aggregation for filtering if necessary
    int numberOfBytesToBuffer =
        proxyServer.getFiltersSource().getMaximumResponseBufferSizeInBytes();
    if (numberOfBytesToBuffer > 0) {
      aggregateContentForFiltering(pipeline, numberOfBytesToBuffer);
    }

    pipeline.addLast(HTTP_RESPONSE_READ_MONITOR_NAME, responseReadMonitor);
    pipeline.addLast(HTTP_REQUEST_WRITTEN_MONITOR_NAME, requestWrittenMonitor);

    // Set idle timeout
    pipeline.addLast("idle", new IdleStateHandler(0, 0, proxyServer.getIdleConnectionTimeout()));

    pipeline.addLast(MAIN_HANDLER_NAME, this);
  }

  /**
   * Do all the stuff that needs to be done after our {@link ConnectionFlow} has succeeded.
   *
   * @param shouldForwardInitialRequest whether we should forward the initial HttpRequest to the
   *     server after the connection has been established.
   * @param flowOwner the client that started this connection flow, i.e. the one whose reading
   *     {@link ClientToProxyConnection#serverConnectionFlowStarted(ProxyToServerConnection)}
   *     stopped and therefore the one that must be told the flow succeeded. This is not {@link
   *     #getClientConnection()} when a pooled connection was borrowed by another client while it
   *     was still connecting.
   */
  void connectionSucceeded(ClientToProxyConnection flowOwner, boolean shouldForwardInitialRequest) {
    // Notify the ChainedProxy and the flow owner before taking connectLock: both are callbacks into
    // code we do not control, and holding the lock across them would stall every client whose chunk
    // is racing this connection's setup in write().
    if (chainedProxy != null) {
      // Notify the ChainedProxy that we successfully connected
      try {
        chainedProxy.connectionSucceeded();
      } catch (Exception e) {
        LOG.error("Unable to record connectionSucceeded", e);
      }
    }
    // The flow owner only resumes reading here; a message it reads from now on is queued by write()
    // and flushed below, still behind the initial request.
    flowOwner.serverConnectionSucceeded(this, shouldForwardInitialRequest);

    // Hold connectLock only for the ordered write section. become(AWAITING_INITIAL) must be inside
    // it: write() decides between queueing and writing directly by reading this state under the
    // same
    // lock, so a racing chunk either queues here or is written after the flush below.
    synchronized (connectLock) {
      boolean forwardInitialRequest = shouldForwardInitialRequest;
      if (initialRequestAbandoned()) {
        if (clientGaveUpOnInitialRequest()) {
          LOG.debug("Closing the connection: its client gave up on the request while connecting");
          failAfterConnectionSucceeded(new Exception("Client gave up on the request"));
          return;
        }
        // another client borrowed the connection while it was connecting: serve that one
        forwardInitialRequest = false;
      }
      try {
        become(AWAITING_INITIAL);
      } catch (Throwable t) {
        // A filter's proxyToServerConnectionSucceeded() threw. become() never committed the state
        // change, and the flow has already settled, so no connecting-state cleanup will run for
        // this attempt: fail the queued writes here or they keep their buffers and their read-gate
        // holds forever.
        LOG.error(
            "Unable to notify filters that the connection to the upstream server succeeded", t);
        failAfterConnectionSucceeded(t);
        return;
      }

      if (forwardInitialRequest) {
        LOG.debug("Writing initial request: {}", initialRequest);
        // A pool may have lent this connection to another client while it was connecting. The
        // initial request is the flow owner's, so its response must go to the flow owner. Queued
        // writes keep their own clients: flushPendingWrites() restores each one's.
        setCurrentClientConnectionForRequest(flowOwner);
        // A pipelined request may have overwritten currentFilters while we were connecting; use
        // the filters that were active for this request.
        if (initialRequestFilters != null) {
          currentFilters = initialRequestFilters;
        }
        try {
          writeWithFilters(
              initialRequest,
              initialRequestFilters != null ? initialRequestFilters : currentFilters,
              initialRequestId);
        } catch (Throwable t) {
          // The request never reached the channel. The flow has already settled and the connection
          // is already AWAITING_INITIAL, so no connecting-state cleanup will run for it: without
          // this, the messages queued while connecting keep their buffers and their read-gate holds
          // forever, and the client that queued them stays paused.
          LOG.error("Unable to write the initial request to the upstream server", t);
          if (initialRequest instanceof ReferenceCounted) {
            ReferenceCounted request = (ReferenceCounted) initialRequest;
            // write(Object) retained the request for the channel write that did not happen. Never
            // drop the last reference: failAfterConnectionSucceeded() below releases the request's
            // own one (and a rejected channel write already releases the message it was handed).
            if (request.refCnt() > 1) {
              request.release();
            }
          }
          failAfterConnectionSucceeded(t);
          return;
        }
      } else {
        LOG.debug("Dropping initial request: {}", initialRequest);
      }

      // we're now done with the initialRequest: it's either been forwarded to the upstream server
      // (HTTP requests), or
      // completely dropped (HTTPS CONNECTs). if the initialRequest is reference counted (typically
      // because the HttpObjectAggregator is in
      // the pipeline to generate FullHttpRequests), we need to manually release it to avoid a
      // memory leak.
      resetInitialRequest();

      // Now that the connection is fully established, send any messages that arrived while it was
      // still connecting (issue #827).
      flushPendingWrites();

      // Phase 2 per-request MITM: release the CONNECT-created connection to pool so subsequent
      // HTTP requests can borrow it via pool.getOrCreateConnection().
      if (releaseToPoolOnConnectComplete) {
        releaseToPoolOnConnectComplete = false;
        releaseToPool();
      }
    }
  }

  /**
   * Terminal cleanup for an attempt whose connection flow has already settled successfully but
   * which cannot be used to forward requests, because the state-transition callback or the initial
   * write threw. No later connecting-state cleanup will run for it, so the queued writes must be
   * failed (releasing their references and read-gate holds) and the connection closed here.
   *
   * <p>The state leaves the connecting states before the drain: {@link #write(Object)} reads that
   * state under {@code connectLock} to decide between queueing and writing directly, and the lock
   * is released before the asynchronous close completes. A write admitted after the drain would
   * otherwise be queued with nothing left to flush or fail it.
   */
  private void failAfterConnectionSucceeded(Throwable cause) {
    become(DISCONNECT_REQUESTED);
    resetInitialRequest();
    failPendingWrites(cause);
    disconnect();
  }

  /**
   * Releases the initial request, at most once per request. It is reached from the success path and
   * from several failure paths, and a failure may arrive after the success path has already run.
   * {@link #initialRequest} itself stays set: retries, 502 responses and idle-timeout handling read
   * it.
   */
  private void resetInitialRequest() {
    HttpRequest request = initialRequest;
    if (request instanceof ReferenceCounted
        && releasedInitialRequest.getAndSet(request) != request) {
      ((ReferenceCounted) request).release();
    }
    initialRequestFilters = null;
    initialRequestId = null;
  }

  /**
   * Build an {@link InetSocketAddress} for the given hostAndPort.
   *
   * @param hostAndPort String representation of the host and port
   * @param proxyServer the current {@link DefaultHttpProxyServer}
   * @return a resolved InetSocketAddress for the specified hostAndPort
   * @throws UnknownHostException if hostAndPort could not be resolved, or if the input string could
   *     not be parsed into a host and port.
   */
  public static InetSocketAddress addressFor(String hostAndPort, DefaultHttpProxyServer proxyServer)
      throws UnknownHostException {
    HostAndPort parsedHostAndPort;
    try {
      parsedHostAndPort = HostAndPort.fromString(hostAndPort);
    } catch (IllegalArgumentException e) {
      // we couldn't understand the hostAndPort string, so there is no way we can resolve it.
      throw new UnknownHostException(hostAndPort);
    }

    String host = parsedHostAndPort.getHost();
    int port = parsedHostAndPort.getPortOrDefault(80);

    return proxyServer.getServerResolver().resolve(host, port);
  }

  /**
   * Similar to {@link #addressFor(String, DefaultHttpProxyServer)} except that it does not resolve
   * the address.
   *
   * @param hostAndPort the host and port to parse.
   * @return an unresolved {@link InetSocketAddress}.
   */
  private static InetSocketAddress unresolvedAddressFor(String hostAndPort) {
    HostAndPort parsedHostAndPort = HostAndPort.fromString(hostAndPort);
    String host = parsedHostAndPort.getHost();
    int port = parsedHostAndPort.getPortOrDefault(80);
    return InetSocketAddress.createUnresolved(host, port);
  }

  void switchToWebSocketProtocol() {
    switchToWebSocketProtocol(null);
  }

  /**
   * @param clientReady completes once the client connection has written the 101 response and is
   *     ready for raw bytes; what the server sends before that is held back. Null if the client
   *     connection is ready already.
   */
  void switchToWebSocketProtocol(final Future<?> clientReady) {
    final List<String> orderedHandlersToRemove =
        Arrays.asList(
            HTTP_REQUEST_WRITTEN_MONITOR_NAME,
            HTTP_RESPONSE_READ_MONITOR_NAME,
            HTTP_PROXY_ENCODER_NAME,
            HTTP_ENCODER_NAME,
            HTTP_DECODER_NAME);
    if (channel.pipeline().get(MAIN_HANDLER_NAME) != null) {
      channel
          .pipeline()
          .replace(
              MAIN_HANDLER_NAME,
              "pipe-to-client",
              new WebSocketFramePipeHandler(
                  clientConnection, currentFilters, false, clientReady, null));
    }
    orderedHandlersToRemove.forEach(this::removeHandlerIfPresent);
    tunneling = true;
  }

  /* *************************************************************************
   * Activity Tracking/Statistics
   *
   * We track statistics on bytes, requests and responses by adding handlers
   * at the appropriate parts of the pipeline (see initChannelPipeline()).
   **************************************************************************/

  private final BytesReadMonitor bytesReadMonitor =
      new BytesReadMonitor() {
        @Override
        protected void bytesRead(int numberOfBytes) {
          FullFlowContext flowContext =
              getClientConnection().flowContextForServerConnection(ProxyToServerConnection.this);
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            tracker.bytesReceivedFromServer(flowContext, numberOfBytes);
          }
        }
      };

  private final ResponseReadMonitor responseReadMonitor =
      new ResponseReadMonitor() {
        @Override
        protected void responseRead(HttpResponse httpResponse) {
          // This monitor runs before readHTTPInitial() takes the answered request off its queue,
          // so the oldest pending request is the one this response answers.
          String requestId = oldestPendingRequestId();
          FullFlowContext flowContext =
              getClientConnection().flowContextForServerConnection(ProxyToServerConnection.this);
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            try {
              tracker.responseReceivedFromServer(flowContext, httpResponse, requestId);
            } catch (Exception e) {
              LOG.error("Unable to responseReceivedFromServer", e);
            }
          }
        }
      };

  private final BytesWrittenMonitor bytesWrittenMonitor =
      new BytesWrittenMonitor() {
        @Override
        protected void bytesWritten(int numberOfBytes) {
          FullFlowContext flowContext =
              getClientConnection().flowContextForServerConnection(ProxyToServerConnection.this);
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            tracker.bytesSentToServer(flowContext, numberOfBytes);
          }
        }
      };

  private final RequestWrittenMonitor requestWrittenMonitor =
      new RequestWrittenMonitor() {
        @Override
        protected void requestWriting(HttpRequest httpRequest) {
          FullFlowContext flowContext =
              getClientConnection().flowContextForServerConnection(ProxyToServerConnection.this);
          try {
            for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
              tracker.requestSentToServer(flowContext, httpRequest);
            }
          } catch (Throwable t) {
            LOG.warn("Error while invoking ActivityTracker on request", t);
          }

          currentFilters.proxyToServerRequestSending();
        }

        @Override
        protected void requestWritten(HttpRequest httpRequest) {}

        @Override
        protected void contentWritten(HttpContent httpContent) {
          if (httpContent instanceof LastHttpContent) {
            currentFilters.proxyToServerRequestSent();
          }
        }
      };

  void recordServerConnected() {
    ClientToProxyConnection clientConn = getClientConnection();
    FullFlowContext flowContext = clientConn.flowContextForServerConnection(this);
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      try {
        tracker.serverConnected(flowContext, remoteAddress);
      } catch (Exception e) {
        LOG.error("Unable to recordServerConnected", e);
      }
    }
  }

  void recordServerDisconnected() {
    ClientToProxyConnection clientConn = getClientConnection();
    FullFlowContext flowContext = clientConn.flowContextForServerConnection(this);
    try {
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        try {
          tracker.serverDisconnected(flowContext, remoteAddress);
        } catch (Exception e) {
          LOG.error("Unable to recordServerDisconnected", e);
        }
      }
    } finally {
      clientConn.clearFlowContextForServerConnection(this);
    }
  }

  void recordConnectionSaturated() {
    ClientToProxyConnection clientConn = getClientConnection();
    FullFlowContext flowContext = clientConn.flowContextForServerConnection(this);
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      try {
        tracker.connectionSaturated(flowContext);
      } catch (Exception e) {
        LOG.error("Unable to recordConnectionSaturated", e);
      }
    }
  }

  void recordConnectionWritable() {
    ClientToProxyConnection clientConn = getClientConnection();
    FullFlowContext flowContext = clientConn.flowContextForServerConnection(this);
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      try {
        tracker.connectionWritable(flowContext);
      } catch (Exception e) {
        LOG.error("Unable to recordConnectionWritable", e);
      }
    }
  }

  void recordConnectionTimedOut() {
    ClientToProxyConnection clientConn = getClientConnection();
    FullFlowContext flowContext = clientConn.flowContextForServerConnection(this);
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      try {
        tracker.connectionTimedOut(flowContext);
      } catch (Exception e) {
        LOG.error("Unable to recordConnectionTimedOut", e);
      }
    }
  }

  void recordConnectionExceptionCaught(Throwable cause) {
    ClientToProxyConnection clientConn = getClientConnection();
    FullFlowContext flowContext = clientConn.flowContextForServerConnection(this);
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      try {
        tracker.connectionExceptionCaught(flowContext, cause);
      } catch (Exception e) {
        LOG.error("Unable to recordConnectionExceptionCaught", e);
      }
    }
  }
}
