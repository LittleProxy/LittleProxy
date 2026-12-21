package org.littleshoot.proxy.impl;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.format.DateTimeFormatter.ofPattern;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.Optional.ofNullable;
import static org.littleshoot.proxy.HttpFiltersAdapter.NOOP_FILTER;
import static org.littleshoot.proxy.impl.ConnectionState.AWAITING_CHUNK;
import static org.littleshoot.proxy.impl.ConnectionState.AWAITING_INITIAL;
import static org.littleshoot.proxy.impl.ConnectionState.AWAITING_PROXY_AUTHENTICATION;
import static org.littleshoot.proxy.impl.ConnectionState.DISCONNECTED;
import static org.littleshoot.proxy.impl.ConnectionState.DISCONNECT_REQUESTED;
import static org.littleshoot.proxy.impl.ConnectionState.NEGOTIATING_CONNECT;

import com.github.f4b6a3.ulid.UlidCreator;
import com.google.errorprone.annotations.CheckReturnValue;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.traffic.GlobalTrafficShapingHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.ActivityTracker;
import org.littleshoot.proxy.ChainedProxy;
import org.littleshoot.proxy.ChainedProxyManager;
import org.littleshoot.proxy.ChainedProxyType;
import org.littleshoot.proxy.FlowContext;
import org.littleshoot.proxy.FullFlowContext;
import org.littleshoot.proxy.HttpFilters;
import org.littleshoot.proxy.HttpFiltersSource;
import org.littleshoot.proxy.ProxyAuthenticator;
import org.littleshoot.proxy.SslEngineSource;

/**
 * Represents a connection from a client to our proxy. Each ClientToProxyConnection can have
 * multiple {@link ProxyToServerConnection}s, at most one per outbound host:port.
 *
 * <p>Once a ProxyToServerConnection has been created for a given server, it is continually reused.
 * The ProxyToServerConnection goes through its own lifecycle of connects and disconnects, with
 * different underlying {@link Channel}s, but only a single ProxyToServerConnection object is used
 * per server. The one exception to this is CONNECT tunneling - if a connection has been used for
 * CONNECT tunneling, that connection will never be reused.
 *
 * <p>As the ProxyToServerConnections receive responses from their servers, they feed these back to
 * the client by calling {@link #respond(ProxyToServerConnection, HttpFilters, HttpRequest,
 * HttpResponse, HttpObject)} .
 */
@NullMarked
public class ClientToProxyConnection extends ProxyConnection<HttpRequest> {
  private static final HttpResponseStatus CONNECTION_ESTABLISHED =
      new HttpResponseStatus(200, "Connection established");

  // Pipeline handler names:
  private static final String HTTP_ENCODER_NAME = "encoder";
  private static final String HTTP_DECODER_NAME = "decoder";
  private static final String HTTP_PROXY_DECODER_NAME = "proxy-protocol-decoder";
  private static final String HTTP_REQUEST_READ_MONITOR_NAME = "requestReadMonitor";
  private static final String HTTP_RESPONSE_WRITTEN_MONITOR_NAME = "responseWrittenMonitor";
  private static final String MAIN_HANDLER_NAME = "handler";

  /** Used for case-insensitive comparisons when checking direct proxy request. */
  private static final Pattern ABSOLUTE_URI_PATTERN =
      Pattern.compile("^(http|ws)://.*", Pattern.CASE_INSENSITIVE);

  /** Keep track of all ProxyToServerConnections by host+port. */
  private final Map<String, ProxyToServerConnection> serverConnectionsByHostAndPort =
      new ConcurrentHashMap<>();

  /**
   * How many reasons this client's reads are currently paused: one per server connection whose
   * connection flow is in progress, plus one per message queued on a connection that is still being
   * established (see {@link #deferredWriteQueued()}). Reading resumes when this reaches zero, so
   * every increment must be matched by exactly one {@link #resumeReadingIfNecessary()}.
   */
  private final AtomicInteger readGateHolds = new AtomicInteger(0);

  /** Keep track of proxy protocol header */
  @Nullable private volatile HAProxyMessage haProxyMessage;

  /** Keep track of how many servers are currently connected. */
  private final AtomicInteger numberOfCurrentlyConnectedServers = new AtomicInteger(0);

  /** Keep track of how many times we were able to reuse a connection. */
  private final AtomicInteger numberOfReusedServerConnections = new AtomicInteger(0);

  /** This is the current server connection that we're using while transferring chunked data. */
  @Nullable private volatile ProxyToServerConnection currentServerConnection;

  /**
   * Sets the current server connection. Package-private so tests can drive disconnect handling
   * without a full request round-trip.
   */
  void setCurrentServerConnection(@Nullable ProxyToServerConnection serverConnection) {
    this.currentServerConnection = serverConnection;
  }

  /**
   * Tracks a server connection for {@code serverHostAndPort} in {@code
   * serverConnectionsByHostAndPort}. Package-private so tests can drive {@link #disconnected()}
   * without a full request round-trip; production code only populates the map in {@code
   * readHTTPInitial} (for non-pooled connections, and for CONNECT over a shared MITM pool).
   */
  void trackServerConnection(String serverHostAndPort, ProxyToServerConnection serverConnection) {
    serverConnectionsByHostAndPort.put(serverHostAndPort, requireNonNull(serverConnection));
  }

  private final Map<ProxyToServerConnection, FullFlowContext> serverFlowContexts =
      new ConcurrentHashMap<>();

  /** The current filters to apply to incoming requests/chunks. */
  private volatile HttpFilters currentFilters = NOOP_FILTER;

  @Nullable private volatile SSLSession clientSslSession;

  /** The host and port of the {@code CONNECT} being MITM'd, or null when not MITMing. */
  private final AtomicReference<@Nullable String> mitmHostAndPort = new AtomicReference<>();

  private final AtomicBoolean authenticated = new AtomicBoolean();

  /** Ensures {@link #recordClientConnected()} fires at most once per connection. */
  private static final boolean CLIENT_CONNECTED_NOT_YET_RECORDED = false;

  private static final boolean CLIENT_CONNECTED_RECORDED = true;
  private final AtomicBoolean clientConnectedRecorded = new AtomicBoolean();

  private final GlobalTrafficShapingHandler globalTrafficShapingHandler;

  /** Cached FlowContext for consistent timing data across client lifecycle events. */
  private final FlowContext clientFlowContext;

  /**
   * A copy of the HTTP request that this connection is currently servicing (null if none). When
   * request aggregation is enabled, the copy holds a pooled buffer and must be released via {@link
   * #resetCurrentRequest()} once the request is done. It is swapped atomically because it is
   * released from both the client event loop ({@code doReadHTTPInitial}, {@code disconnected}) and
   * the server event loop ({@code respond}).
   */
  private final AtomicReference<@Nullable HttpRequest> currentRequest = new AtomicReference<>();

  /**
   * The running timers of {@link HttpFilters#requestTimeout()}, by the request they limit
   * (identity, the very object written to the server and paired with its response). A client can
   * pipeline requests, so several can be waiting at once, each with its own timer. Whoever removes
   * a timer from this map owns it: the response that completes the request (on the server's event
   * loop) cancels it, and the timer itself (on the client's event loop) only acts if it is still
   * here, so exactly one of the two wins.
   */
  private final Map<HttpRequest, RequestTimeout> requestTimeouts =
      Collections.synchronizedMap(new IdentityHashMap<>());

  /**
   * The timer of the request most recently read, or null if it has none. Responses the proxy itself
   * generates (short-circuit, 502, 504, CONNECT) answer that request.
   */
  @Nullable private volatile RequestTimeout latestRequestTimeout;

  /**
   * How many requests read by {@link #doReadHTTPInitial} are still waiting for their whole response
   * to reach the client. A client can pipeline requests, so this can be more than one, and only
   * when it is exactly one can the proxy answer a request on its own (a 504 for a request timeout)
   * without the client taking the answer for the response to another request, or the answer landing
   * in the middle of another response. Decremented when the write that completes a response
   * finishes; never below zero, so a response to a request that was not counted can only make the
   * proxy close instead of answering 504, never the other way round.
   */
  private final AtomicInteger unansweredRequests = new AtomicInteger();

  /**
   * How many {@link #respond} calls have not finished writing to the client channel yet. {@code
   * respond()} runs on the server's event loop: it clears {@link #currentRequest}, runs the
   * response filters and only then hands the write to the client's event loop. While this is above
   * zero the client is not idle, even though it has no current request and nothing was written to
   * its channel yet (#875). Decremented on the client's event loop when the write finishes, in the
   * same step in which the channel's idle timer sees the write.
   */
  private final AtomicInteger responsesInFlight = new AtomicInteger();

  /** Set when request buffering is enabled, to tell when a buffered request started arriving. */
  @Nullable private volatile SelectiveRequestBuffering requestBuffering;

  private static final class RequestTimeout {
    private final HttpRequest request;
    private final Duration duration;
    @Nullable private volatile ScheduledFuture<?> timer;

    /**
     * The shared pooled server connection the request was written to, if any. Not a connection this
     * client tracks in {@link #serverConnectionsByHostAndPort}: {@link #disconnected()} takes care
     * of those.
     */
    @Nullable private volatile ProxyToServerConnection pooledServerConnection;

    private RequestTimeout(HttpRequest request, Duration duration) {
      this.request = request;
      this.duration = duration;
    }
  }

  /**
   * The identifier of the request most recently read from the client, or null when no {@link
   * org.littleshoot.proxy.ActivityTracker} is registered. Used to pair responses the proxy itself
   * generates (short-circuit, CONNECT, 407) with the request they answer.
   */
  @Nullable private volatile String currentClientRequestId;

  /**
   * Pairs each proxied {@link HttpResponse} written to the client with the identifier of the
   * request that produced it. The response object itself is the key (identity-based), so no
   * ordering between the write and concurrent client-channel activity can mispair the IDs: the
   * response written monitor looks the ID up by the very object it observes. Entries are removed
   * when the response is written and the whole map is cleared on disconnect.
   *
   * <p>Must be an {@link IdentityHashMap}: Netty's {@code HttpResponse} implementations define
   * {@code equals}/{@code hashCode} over headers and content, which is costly, makes two equal
   * responses collide on one key, and loses the entry if the headers change before the write.
   */
  private final Map<HttpResponse, String> responseRequestIds =
      Collections.synchronizedMap(new IdentityHashMap<>());

  private final ClientDetails clientDetails = new ClientDetails();

  ClientToProxyConnection(
      final DefaultHttpProxyServer proxyServer,
      @Nullable SslEngineSource sslEngineSource,
      boolean authenticateClients,
      ChannelPipeline pipeline,
      GlobalTrafficShapingHandler globalTrafficShapingHandler) {
    super(AWAITING_INITIAL, proxyServer, false);
    this.clientFlowContext = new FlowContext(this);

    initChannelPipeline(pipeline, sslEngineSource, authenticateClients);

    this.globalTrafficShapingHandler = globalTrafficShapingHandler;

    LOG.debug("Created ClientToProxyConnection");
  }

  @Override
  protected void readHAProxyMessage(HAProxyMessage msg) {
    haProxyMessage = msg;
    // PROXY header available: fire the deferred clientConnected now (guarded).
    recordClientConnected();
  }

  /* *************************************************************************
   * Reading
   **************************************************************************/

  /** Most recent request target, independent of the operational upstream connection pointer. */
  @Nullable private volatile String logTarget;

  @Override
  @Nullable
  protected String getLogTarget() {
    return logTarget;
  }

  @Override
  protected void read(Object msg) {
    // Refresh before the base class logs the message, so that line names the new request's target.
    if (msg instanceof HttpRequest && !isTunneling()) {
      logTarget = identifyHostAndPort((HttpRequest) msg);
    }
    super.read(msg);
  }

  @Override
  ConnectionState readHTTPInitial(HttpRequest httpRequest) {
    // Refresh before authentication, decoder errors, or filters can reject the request, so a
    // rejected keep-alive request does not keep the previous target in its log lines.
    logTarget = identifyHostAndPort(httpRequest);
    LOG.debug("Received raw request: {}", httpRequest);

    // Earliest point to report connected for connections with no PROXY header (guarded; no-op if
    // already fired).
    recordClientConnected();

    // if we cannot parse the request, immediately return a 400 and close the connection, since we
    // do not know what state
    // the client thinks the connection is in
    if (httpRequest.decoderResult().isFailure()) {
      LOG.debug(
          "Could not parse request from client. Decoder result: {}",
          httpRequest.decoderResult().toString());

      FullHttpResponse response =
          ProxyUtils.createFullHttpResponse(
              HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST, "Unable to parse HTTP request");
      HttpUtil.setKeepAlive(response, false);

      respondWithShortCircuitResponse(response);

      return DISCONNECT_REQUESTED;
    }

    boolean authenticationRequired = authenticationRequired(httpRequest);

    if (authenticationRequired) {
      LOG.debug("Not authenticated!!");
      return AWAITING_PROXY_AUTHENTICATION;
    } else {
      return doReadHTTPInitial(httpRequest);
    }
  }

  /**
   * Reads an {@link HttpRequest}.
   *
   * <p>If we don't yet have a {@link ProxyToServerConnection} for the desired server, this takes
   * care of creating it.
   *
   * <p>Note - the "server" could be a chained proxy, not the final endpoint for the request.
   */
  private ConnectionState doReadHTTPInitial(HttpRequest httpRequest) {
    SelectiveRequestBuffering buffering = requestBuffering;
    long requestStartNanos =
        buffering == null ? System.nanoTime() : buffering.currentRequestStartNanos();
    unansweredRequests.incrementAndGet();
    // Make a copy of the original request, releasing the copy of the previous one (if any)
    HttpRequest originalRequest = copy(httpRequest);
    ReferenceCountUtil.release(currentRequest.getAndSet(originalRequest));

    // Set up our filters based on the original request. If the HttpFiltersSource returns null
    // (meaning the request/response
    // should not be filtered), fall back to the default no-op filter source.
    HttpFilters filterInstance = proxyServer.getFiltersSource().filterRequest(originalRequest, ctx);
    currentFilters = requireNonNullElse(filterInstance, NOOP_FILTER);
    if (!startRequestTimeout(httpRequest, currentFilters.requestTimeout(), requestStartNanos)) {
      // the upload of a buffered request, or creating its filters, took up all its time: answer it
      // before the filters can, and don't forward it to the server
      requestTimedOut(requireNonNull(latestRequestTimeout));
      return DISCONNECT_REQUESTED;
    }

    // Send the request through the clientToProxyRequest filter, and respond with the short-circuit
    // response if required
    HttpResponse clientToProxyFilterResponse = currentFilters.clientToProxyRequest(httpRequest);

    if (clientToProxyFilterResponse != null) {
      LOG.debug(
          "Responding to client with short-circuit response from filter: {}",
          clientToProxyFilterResponse);

      boolean keepAlive = respondWithShortCircuitResponse(clientToProxyFilterResponse);
      if (keepAlive) {
        return AWAITING_INITIAL;
      } else {
        return DISCONNECT_REQUESTED;
      }
    }

    // if origin-form requests are not explicitly enabled, short-circuit requests that treat the
    // proxy as the
    // origin server, to avoid infinite loops
    if (!proxyServer.isAllowRequestsToOriginServer() && isRequestToOriginServer(httpRequest)) {
      boolean keepAlive = writeBadRequest(httpRequest);
      if (keepAlive) {
        return AWAITING_INITIAL;
      } else {
        return DISCONNECT_REQUESTED;
      }
    }

    // Identify our server and chained proxy
    String serverHostAndPort = identifyHostAndPort(httpRequest);

    LOG.debug("Ensuring that hostAndPort are available in {}", httpRequest.uri());
    if (StringUtils.isBlank(serverHostAndPort)) {
      LOG.warn("No host and port found in {}", httpRequest.uri());
      boolean keepAlive = writeBadGateway(httpRequest);
      return keepAlive ? AWAITING_INITIAL : DISCONNECT_REQUESTED;
    }

    LOG.debug("Finding ProxyToServerConnection for: {}", serverHostAndPort);

    // Use the shared connection pool if enabled (disabled by default for backwards compatibility)
    ServerConnectionPool pool = proxyServer.getServerConnectionPool();
    boolean usePool = pool != null;
    boolean isConnect = ProxyUtils.isCONNECT(httpRequest);
    boolean poolSharedMitm = usePool && proxyServer.isPoolSharedMitmConnections();
    boolean poolPerRequest = usePool && proxyServer.isPoolPerRequestInMitm();
    boolean useSharedPool =
        usePool
            && !isTunneling()
            && !ProxyUtils.isSwitchingToWebSocketProtocol(httpRequest)
            && (poolPerRequest || !isMitming())
            && (poolSharedMitm || !isConnect);

    boolean newConnectionRequired = false;
    if (!useSharedPool) {
      // For non-pooled mode, CONNECT, tunneling (WebSocket), or MITM, use dedicated connections
      LOG.debug(
          "Not using shared pool for: {} (pool enabled: {}, is CONNECT: {}, is Tunneling: {}, is MITM: {})",
          serverHostAndPort,
          usePool,
          ProxyUtils.isCONNECT(httpRequest),
          isTunneling(),
          isMitming());
      currentServerConnection = serverConnectionsByHostAndPort.get(serverHostAndPort);
      if (currentServerConnection == null) {
        newConnectionRequired = true;
      }
    } else {
      // For regular requests with pool enabled, get from shared pool
      newConnectionRequired = true;
    }

    if (newConnectionRequired) {
      try {
        // Create dedicated connection for non-pooled/CONNECT/tunneling/MITM, or use pool
        if (!useSharedPool) {
          currentServerConnection =
              ProxyToServerConnection.create(
                  proxyServer,
                  this,
                  serverHostAndPort,
                  currentFilters,
                  httpRequest,
                  globalTrafficShapingHandler);
        } else {
          // Use the shared pool for regular requests
          // Resolve ChainedProxy address before pooling to segregate connections by upstream route
          ChainedProxy chainedProxy = null;
          ChainedProxyManager chainedProxyManager = proxyServer.getChainProxyManager();
          if (chainedProxyManager != null) {
            Queue<ChainedProxy> chainedProxies = new ConcurrentLinkedQueue<>();
            chainedProxyManager.lookupChainedProxies(
                httpRequest, chainedProxies, getClientDetails());
            if (!chainedProxies.isEmpty()) {
              chainedProxy = chainedProxies.poll();
            }
          }
          InetSocketAddress chainedProxyAddress =
              chainedProxy != null ? chainedProxy.getChainedProxyAddress() : null;
          currentServerConnection =
              pool.getOrCreateConnection(
                  serverHostAndPort, chainedProxyAddress, this, currentFilters, httpRequest);
        }

        if (currentServerConnection == null) {
          LOG.debug("Unable to create server connection, probably no chained proxies available");
          boolean keepAlive = writeBadGateway(httpRequest);
          resumeReading();
          if (keepAlive) {
            return AWAITING_INITIAL;
          } else {
            return DISCONNECT_REQUESTED;
          }
        }

        // Remember the connection for tracking (for non-pooled connections or
        // CONNECT/tunneling/MITM). In per-request MITM mode, CONNECT connections are
        // released to pool after flow completes, so they don't need session tracking.
        if (!useSharedPool || (isConnect && !poolPerRequest)) {
          serverConnectionsByHostAndPort.put(
              serverHostAndPort, requireNonNull(currentServerConnection));
        }
      } catch (UnknownHostException uhe) {
        LOG.info("Bad Host {}", httpRequest.uri());
        boolean keepAlive = writeBadGateway(httpRequest);
        resumeReading();
        if (keepAlive) {
          return AWAITING_INITIAL;
        } else {
          return DISCONNECT_REQUESTED;
        }
      }
    } else {
      LOG.debug("Reusing existing server connection: {}", currentServerConnection);
      numberOfReusedServerConnections.incrementAndGet();
    }

    // For pooled connections, set the current client connection before writing
    // This allows the server connection to know where to send the response
    // Set for pooled requests including CONNECT and MITM when pool flags are active,
    // so that reused connections route responses to the correct client
    if (usePool
        && !isTunneling()
        && !ProxyUtils.isSwitchingToWebSocketProtocol(httpRequest)
        && currentServerConnection != null
        && (poolPerRequest
            || poolSharedMitm
            || (!ProxyUtils.isCONNECT(httpRequest) && !isMitming()))) {
      currentServerConnection.setCurrentClientConnectionForRequest(this);
    }

    modifyRequestHeadersToReflectProxying(httpRequest);

    HttpResponse proxyToServerFilterResponse = currentFilters.proxyToServerRequest(httpRequest);
    if (proxyToServerFilterResponse != null) {
      LOG.debug(
          "Responding to client with short-circuit response from filter: {}",
          proxyToServerFilterResponse);

      // A connection this client tracks (shared MITM connections pooled per client session) stays
      // with it, as after a response from the server, until the client disconnects. Released now,
      // another client could borrow it while this one still tracks it.
      if (usePool
          && currentServerConnection != null
          && !serverConnectionsByHostAndPort.containsValue(currentServerConnection)) {
        currentServerConnection.setCurrentClientConnectionForRequest(null);
        currentServerConnection.releaseToPool();
      }

      boolean keepAlive = respondWithShortCircuitResponse(proxyToServerFilterResponse);
      if (keepAlive) {
        return AWAITING_INITIAL;
      } else {
        return DISCONNECT_REQUESTED;
      }
    }

    RequestTimeout timeout = latestRequestTimeout;
    if (timeout != null
        && usePool
        && !serverConnectionsByHostAndPort.containsValue(currentServerConnection)) {
      timeout.pooledServerConnection = currentServerConnection;
    }

    LOG.debug("Writing request to ProxyToServerConnection");
    // Pass the current request's ID along with the write so the server side can pair the response
    // with this request (the write may be deferred by the connection flow).
    requireNonNull(currentServerConnection)
        .write(httpRequest, currentFilters, currentClientRequestId);

    // Figure out our next state
    if (ProxyUtils.isCONNECT(httpRequest)) {
      return NEGOTIATING_CONNECT;
    } else if (ProxyUtils.isChunked(httpRequest)) {
      return AWAITING_CHUNK;
    } else {
      return AWAITING_INITIAL;
    }
  }

  /**
   * Returns true if the specified request is a request to an origin server, rather than to a proxy
   * server. If this request is being MITM'd, this method always returns false. The format of
   * requests to a proxy server are defined in RFC 7230, section 5.3.2 (all other requests are
   * considered requests to an origin server):
   *
   * <pre>
   * When making a request to a proxy, other than a CONNECT or server-wide
   * OPTIONS request (as detailed below), a client MUST send the target
   * URI in absolute-form as the request-target.
   * [...]
   * An example absolute-form of request-line would be:
   * GET <a href="https://www.example.org/pub/WWW/TheProject.html">https://www.example.org/pub/WWW/TheProject.html</a> HTTP/1.1
   * To allow for transition to the absolute-form for all requests in some
   * future version of HTTP, a server MUST accept the absolute-form in
   * requests, even though HTTP/1.1 clients will only send them in
   * requests to proxies.
   * </pre>
   *
   * @param httpRequest the request to evaluate
   * @return true if the specified request is a request to an origin server, otherwise false
   */
  private boolean isRequestToOriginServer(HttpRequest httpRequest) {
    // while MITMing, all HTTPS requests are requests to the origin server, since the client does
    // not know
    // the request is being MITM'd by the proxy
    if (httpRequest.method() == HttpMethod.CONNECT || isMitming()) {
      return false;
    }

    // direct requests to the proxy have the path only without a scheme
    String uri = httpRequest.uri();
    return !ABSOLUTE_URI_PATTERN.matcher(uri).matches();
  }

  @Override
  protected void readHTTPChunk(HttpContent chunk) {
    if (currentServerConnection == null) {
      LOG.warn("Cannot forward HTTP chunk: no server connection");
      return;
    }
    currentFilters.clientToProxyRequest(chunk);
    currentFilters.proxyToServerRequest(chunk);

    currentServerConnection.write(chunk);
  }

  @Override
  protected void readRaw(ByteBuf buf) {
    if (currentServerConnection == null) {
      LOG.warn("Cannot forward raw data: no server connection");
      return;
    }
    currentServerConnection.write(buf);
  }

  /* *************************************************************************
   * Writing
   **************************************************************************/

  /**
   * Send a response to the client.
   *
   * @param serverConnection the ProxyToServerConnection that's responding
   * @param filters the filters to apply to the response
   * @param currentHttpRequest the HttpRequest that prompted this response
   * @param currentHttpResponse the HttpResponse corresponding to this data (when doing chunked
   *     transfers, this is the initial HttpResponse object that came in before the other chunks)
   * @param httpObject the data with which to respond
   */
  void respond(
      ProxyToServerConnection serverConnection,
      HttpFilters filters,
      HttpRequest currentHttpRequest,
      HttpResponse currentHttpResponse,
      HttpObject httpObject,
      @Nullable String requestId) {
    // raised before currentRequest is cleared, so that the client's idle timeout never sees a
    // cleared request without its response in flight
    responsesInFlight.incrementAndGet();
    boolean writing = false;
    try {
      writing =
          writeResponse(
              serverConnection,
              filters,
              currentHttpRequest,
              currentHttpResponse,
              httpObject,
              requestId);
    } finally {
      if (!writing) {
        responsesInFlight.decrementAndGet();
      }
    }
  }

  /**
   * @return whether the response was handed to the client channel. If so, the write's listener
   *     decrements {@link #responsesInFlight}.
   */
  private boolean writeResponse(
      ProxyToServerConnection serverConnection,
      HttpFilters filters,
      HttpRequest currentHttpRequest,
      HttpResponse currentHttpResponse,
      HttpObject httpObject,
      @Nullable String requestId) {
    // we are sending the response to the client, so we are done handling this request. An interim
    // response (e.g. 100 Continue) is not the response: the request still waits for its final one,
    // and must still get a 502 or 504 if the server never sends it.
    boolean finalResponse =
        currentHttpResponse == null
            || !ProxyToServerConnection.isInterimResponse(currentHttpResponse);
    if (finalResponse) {
      resetCurrentRequest();
    }

    httpObject = filters.serverToProxyResponse(httpObject);
    if (httpObject == null) {
      forceDisconnect(serverConnection);
      return false;
    }

    final boolean isSwitchingToWebSocketProtocol;
    if (httpObject instanceof HttpResponse) {
      HttpResponse httpResponse = (HttpResponse) httpObject;

      isSwitchingToWebSocketProtocol = ProxyUtils.isSwitchingToWebSocketProtocol(httpResponse);

      // if this HttpResponse does not have any means of signaling the end of the message body other
      // than closing
      // the connection, convert the message to a "Transfer-Encoding: chunked" HTTP response. This
      // avoids the need
      // to close the client connection to indicate the end of the message. (Responses to HEAD
      // requests "must be" empty.)
      if (!ProxyUtils.isHEAD(currentHttpRequest)
          && !ProxyUtils.isResponseSelfTerminating(httpResponse)) {
        // if this is not a FullHttpResponse,  duplicate the HttpResponse from the server before
        // sending it to
        // the client. this allows us to set the Transfer-Encoding to chunked without interfering
        // with netty's
        // handling of the response from the server. if we modify the original HttpResponse from the
        // server,
        // netty will not generate the appropriate LastHttpContent when it detects the connection
        // closure from
        // the server (see HttpObjectDecoder#decodeLast). (This does not apply to FullHttpResponses,
        // for which
        // netty already generates the empty final chunk when Transfer-Encoding is chunked.)
        if (!(httpResponse instanceof FullHttpResponse)) {
          HttpResponse duplicateResponse = ProxyUtils.duplicateHttpResponse(httpResponse);

          // set the httpObject and httpResponse to the duplicated response, to allow all other
          // standard processing
          // (filtering, header modification for proxying, etc.) to be applied.
          httpObject = httpResponse = duplicateResponse;
        }

        HttpUtil.setTransferEncodingChunked(httpResponse, true);
      }

      // With MITM, closing the server connection also closes the client connection (see
      // serverDisconnected), so check this before the Connection header is stripped. A transparent
      // proxy doesn't strip it, so there is nothing to restore.
      boolean closingClientConnection =
          isMitming() && !proxyServer.isTransparent() && !HttpUtil.isKeepAlive(httpResponse);

      fixHttpVersionHeaderIfNecessary(httpResponse);
      modifyResponseHeadersToReflectProxying(httpResponse);

      if (closingClientConnection) {
        // Tell the client, so it doesn't send its next request over a connection about to close.
        HttpUtil.setKeepAlive(httpResponse, false);
      }

      // modifyResponseHeadersToReflectProxying strips hop-by-hop headers (Upgrade, Connection),
      // but a WebSocket upgrade response requires both to be present for the client to switch
      // protocols. Re-add them after the general stripping.
      if (isSwitchingToWebSocketProtocol) {
        httpResponse.headers().set(HttpHeaderNames.UPGRADE, "websocket");
        httpResponse.headers().set(HttpHeaderNames.CONNECTION, "Upgrade");
      }
    } else {
      isSwitchingToWebSocketProtocol = false;
    }

    final HttpObject filteredhttpObject = filters.proxyToClientResponse(httpObject);
    if (filteredhttpObject == null) {
      forceDisconnect(serverConnection);
      return false;
    }

    // the request is done once the whole response has reached the client
    boolean completesRequest =
        isSwitchingToWebSocketProtocol
            || (finalResponse && ProxyUtils.isLastChunk(filteredhttpObject));
    RequestTimeout completedTimeout =
        completesRequest ? requestTimeouts.get(currentHttpRequest) : null;
    final ChannelPromise clientReadyForRawBytes =
        isSwitchingToWebSocketProtocol ? channel.newPromise() : null;
    if (isSwitchingToWebSocketProtocol) {
      serverConnection.switchToWebSocketProtocol(clientReadyForRawBytes);
      // The client may send its first frame as soon as it sees the 101, so stop parsing HTTP
      // before the 101 is written, not after.
      stopParsingHttpForWebSocket(serverConnection);
    }
    if (filteredhttpObject instanceof HttpResponse && requestId != null) {
      // Pair this response object with its request's ID so the response written monitor reports
      // the ID of the request that produced it, by the identity of the object it observes.
      responseRequestIds.put((HttpResponse) filteredhttpObject, requestId);
    }
    write(filteredhttpObject)
        .addListener(
            l -> {
              responsesInFlight.decrementAndGet();
              if (completesRequest) {
                requestAnswered();
              }
              if (l.isSuccess()) {
                completeRequestTimeout(completedTimeout);
              }
              if (isSwitchingToWebSocketProtocol) {
                runAfterUpgradeResponseWritten(
                    () -> {
                      removeOutboundHttpHandlers();
                      // only now may what the server sent after its 101 follow ours
                      if (l.isSuccess()) {
                        clientReadyForRawBytes.trySuccess();
                      } else {
                        clientReadyForRawBytes.tryFailure(l.cause());
                      }
                    });
              } else if (ProxyUtils.isLastChunk(filteredhttpObject)) {
                writeEmptyBuffer();
              }

              closeConnectionsAfterWriteIfNecessary(
                  serverConnection, currentHttpRequest, currentHttpResponse, filteredhttpObject);
            });
    return true;
  }

  private void resetCurrentRequest() {
    ReferenceCountUtil.release(currentRequest.getAndSet(null));
  }

  /**
   * Hands the inbound side of the client channel over to a raw WebSocket pipe. Must run before the
   * 101 Switching Protocols response is written: the client may send its first frame as soon as it
   * receives that response, and the HTTP decoder would reject it. Bytes the decoder has already
   * buffered are passed on to the pipe handler when the decoder is removed.
   */
  private void stopParsingHttpForWebSocket(final ProxyToServerConnection serverConnection) {
    if (channel.pipeline().get(MAIN_HANDLER_NAME) != null) {
      channel
          .pipeline()
          .replace(
              MAIN_HANDLER_NAME,
              "pipe-to-server",
              new WebSocketFramePipeHandler(
                  serverConnection, currentFilters, true, null, this::disconnected));
    }
    removeHandlerIfPresent(HTTP_REQUEST_READ_MONITOR_NAME);
    removeHandlerIfPresent(HTTP_PROXY_DECODER_NAME);
    removeHandlerIfPresent(HTTP_DECODER_NAME);
  }

  /**
   * Test hook: while set and not complete, the cleanup that follows a written 101 Switching
   * Protocols response waits for it, holding the connection in the state where the response is out
   * but the cleanup has not run. Always null in production.
   */
  static volatile CompletableFuture<Void> upgradeCleanupGate = null;

  private void runAfterUpgradeResponseWritten(final Runnable cleanup) {
    final CompletableFuture<Void> gate = upgradeCleanupGate;
    if (gate == null) {
      cleanup.run();
    } else {
      gate.whenComplete((result, error) -> channel.eventLoop().execute(cleanup));
    }
  }

  /** Removes the outbound HTTP handlers, once the 101 Switching Protocols response is written. */
  private void removeOutboundHttpHandlers() {
    removeHandlerIfPresent(HTTP_RESPONSE_WRITTEN_MONITOR_NAME);
    removeHandlerIfPresent(HTTP_ENCODER_NAME);
  }

  /* *************************************************************************
   * Connection Lifecycle
   **************************************************************************/

  /** Tells the Client that its HTTP CONNECT request was successful. */
  final ConnectionFlowStep<HttpRequest> RespondCONNECTSuccessful =
      new ConnectionFlowStep<>(this, NEGOTIATING_CONNECT) {
        @Override
        boolean shouldSuppressInitialRequest() {
          return true;
        }

        protected Future<?> execute() {
          LOG.debug("Responding with CONNECT successful");
          // The CONNECT request is done: from now on the channel carries either a raw tunnel or
          // (with MITM) new requests, so no HTTP response will ever release its copy.
          resetCurrentRequest();
          // the request timeout covers establishing the tunnel, not the tunnel itself
          RequestTimeout connectTimeout = latestRequestTimeout;
          HttpResponse response =
              ProxyUtils.createFullHttpResponse(HttpVersion.HTTP_1_1, CONNECTION_ESTABLISHED);
          ProxyUtils.addVia(response, proxyServer.getProxyAlias());
          // Pair the CONNECT response with the CONNECT request's ID.
          if (currentClientRequestId != null) {
            responseRequestIds.put(response, currentClientRequestId);
          }
          return writeToChannel(response)
              .addListener(
                  l -> {
                    requestAnswered();
                    if (l.isSuccess()) {
                      completeRequestTimeout(connectTimeout);
                    }
                  });
        }
      };

  /** On connect of the client, start waiting for an initial {@link HttpRequest}. */
  @Override
  protected void connected() {
    super.connected();
    become(AWAITING_INITIAL);
    // recordClientConnected() is deferred, not called here: with PROXY protocol it must wait for
    // the
    // header so it reports the real client address (readHAProxyMessage); otherwise it fires on the
    // first request (readHTTPInitial). The header isn't available yet at channel-active time.
  }

  /**
   * Called when {@code serverConnection} closed after a request was written to it but before the
   * response to that request was complete. Without this, a client whose connection to the proxy
   * stays open would wait forever for a response that will never come (#854).
   *
   * <p>If no part of the response has reached the client yet, it gets a 502 Bad Gateway. If the
   * response was cut off in the middle, the only way left to tell the client is to close its
   * connection.
   *
   * <p>Runs on the client's event loop, see {@link #onClientEventLoop(Runnable)}.
   *
   * @param responseStarted whether the server had already started sending the response
   */
  void serverClosedBeforeResponseCompleted(
      ProxyToServerConnection serverConnection, boolean responseStarted) {
    onClientEventLoop(() -> answerServerClose(serverConnection, responseStarted));
  }

  private void answerServerClose(
      ProxyToServerConnection serverConnection, boolean responseStarted) {
    if (currentServerConnection != serverConnection || isTunneling()) {
      // not the connection this client is waiting on, or raw bytes for which no HTTP response fits
      return;
    }
    // Keep currentServerConnection as it is: a DISCONNECTED server connection reconnects on its
    // next write.
    if (responseStarted) {
      LOG.warn("Server closed the connection in the middle of the response, closing the client");
      disconnect();
      return;
    }
    // currentRequest is cleared once any response reaches the client (e.g. a 504 after an idle
    // timeout); if it is gone, the client is not waiting for anything any more.
    HttpRequest request = currentRequest.get();
    if (request == null) {
      return;
    }
    LOG.warn("Server closed the connection before responding to {}", request.uri());
    boolean clientStillSendingBody = is(AWAITING_CHUNK);
    boolean keepAlive = writeBadGateway(request);
    afterAnsweringUnansweredRequest(clientStillSendingBody, keepAlive);
  }

  /**
   * Called when the idle timeout fired on {@code serverConnection}. Answers 504 if this client is
   * waiting for its response. Runs on the client's event loop, see {@link
   * #onClientEventLoop(Runnable)}.
   */
  void timedOut(ProxyToServerConnection serverConnection) {
    onClientEventLoop(() -> answerServerTimeout(serverConnection));
  }

  private void answerServerTimeout(ProxyToServerConnection serverConnection) {
    // Only while a request awaits its response. Not by comparing lastReadTime: an interim response
    // (e.g. 100 Continue) makes the server read in the same millisecond as the client, or later,
    // without answering the request.
    if (currentServerConnection == serverConnection && currentRequest.get() != null) {
      // the idle timeout fired on the active server connection. send a timeout response to the
      // client.
      LOG.warn("Server timed out: {}", currentServerConnection);
      currentFilters.serverToProxyResponseTimedOut();
      boolean clientStillSendingBody = is(AWAITING_CHUNK);
      boolean keepAlive = writeGatewayTimeout(currentRequest.get());
      afterAnsweringUnansweredRequest(clientStillSendingBody, keepAlive);
    }
  }

  /**
   * Starts the timer of the {@link HttpFilters#requestTimeout()} of the request just read. The
   * timers of earlier requests keep running: they may still be waiting for their (pipelined)
   * responses. Runs on the client's event loop, and so does the timer.
   *
   * <p>The time counts from the arrival of the request head. A buffered request only gets here once
   * its whole body has been received, and the time that took counts too, as does the time {@link
   * HttpFiltersSource#filterRequest} took: if it is already up, the timer fires right away.
   *
   * @param request the request, as written to the server and paired with its response
   * @param duration the request's timeout; null, zero or negative means no timeout
   * @param requestStartNanos when the request head arrived, by {@link System#nanoTime()}
   * @return false if the time is already up (e.g. a buffered request whose upload took all of it):
   *     the timer is then registered as {@link #latestRequestTimeout} but not started, and the
   *     caller must call {@link #requestTimedOut} itself
   */
  private boolean startRequestTimeout(
      HttpRequest request, @Nullable Duration duration, long requestStartNanos) {
    latestRequestTimeout = null;
    Channel ch = channel;
    if (duration == null || duration.isZero() || duration.isNegative() || ch == null) {
      return true;
    }
    long delayNanos = duration.toNanos() - (System.nanoTime() - requestStartNanos);

    RequestTimeout timeout = new RequestTimeout(request, duration);
    requestTimeouts.put(request, timeout);
    latestRequestTimeout = timeout;
    if (delayNanos <= 0) {
      return false;
    }
    try {
      timeout.timer =
          ch.eventLoop().schedule(() -> requestTimedOut(timeout), delayNanos, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      LOG.debug("Not starting the request timeout: event loop is shutting down", e);
      requestTimeouts.remove(request, timeout);
    }
    return true;
  }

  /** Called when the write that completes the response to a request has finished. */
  private void requestAnswered() {
    unansweredRequests.getAndUpdate(n -> Math.max(0, n - 1));
  }

  /**
   * Stops the timer of a request whose whole response has reached the client.
   *
   * @param timeout the request's timer, or null if it has none
   */
  private void completeRequestTimeout(@Nullable RequestTimeout timeout) {
    if (timeout != null && requestTimeouts.remove(timeout.request, timeout)) {
      cancel(timeout);
    }
  }

  /** Stops the timers of all requests, when the client disconnects. */
  private void cancelAllRequestTimeouts() {
    latestRequestTimeout = null;
    synchronized (requestTimeouts) {
      requestTimeouts.values().forEach(ClientToProxyConnection::cancel);
      requestTimeouts.clear();
    }
  }

  private static void cancel(RequestTimeout timeout) {
    ScheduledFuture<?> timer = timeout.timer;
    if (timer != null) {
      timer.cancel(false);
    }
  }

  /**
   * Called on the client's event loop when the {@link HttpFilters#requestTimeout()} of a request is
   * up. Closes the client connection, which also closes the server connections it uses: the server
   * may still answer, and its response must not be taken for the response to a later request.
   *
   * <p>If this is the only request waiting for its response and no part of that response is on its
   * way to the client, the client first gets a 504. Otherwise a 504 could land in the middle of a
   * response, or be taken for the response to an earlier pipelined request, so the connection is
   * just closed, at once: the client may have stopped reading, and waiting for the pending output
   * to drain could take forever.
   */
  private void requestTimedOut(RequestTimeout timeout) {
    if (!requestTimeouts.remove(timeout.request, timeout)) {
      // the request completed while the timer was firing
      return;
    }
    ProxyToServerConnection pooled = timeout.pooledServerConnection;
    if (pooled != null) {
      // before the filters' timeout callback: a connection that finishes its setup meanwhile must
      // not forward the request the client is about to be told timed out
      pooled.abandonInitialRequest(this, timeout.request);
    }
    try {
      answerTimedOutRequest(timeout);
    } finally {
      // Closing the client doesn't close a shared pooled server connection: it would stay borrowed
      // by the abandoned request. Close it only now that the 504 is on its way: closing a
      // connection still being set up fails the setup, whose 502 must not overtake the 504.
      if (pooled != null) {
        pooled.closeIfStillServing(this, timeout.request);
      }
    }
  }

  /** Answers a timed-out request with a 504, or closes the client: see {@link #requestTimedOut}. */
  private void answerTimedOutRequest(RequestTimeout timeout) {
    // currentRequest is cleared once any response starts going to the client
    HttpRequest request = currentRequest.get();
    if (timeout != latestRequestTimeout
        || unansweredRequests.get() != 1
        || request == null
        || isTunneling()) {
      LOG.warn(
          "Request timed out after {} with its response pending or in progress, closing the client: {}",
          timeout.duration,
          timeout.request.uri());
      Channel ch = channel;
      if (ch != null) {
        ch.close();
      }
      return;
    }
    LOG.warn("Request timed out after {}: {}", timeout.duration, request.uri());
    try {
      currentFilters.serverToProxyResponseTimedOut();
      FullHttpResponse response = createGatewayTimeout(request);
      HttpUtil.setKeepAlive(response, false);
      become(DISCONNECT_REQUESTED);
      // closes the client after the response: it restores "Connection: close" even if a filter
      // removed it
      respondWithShortCircuitResponse(response);
    } catch (RuntimeException e) {
      // thrown by a filter. Nobody else would see it: the timer's future swallows it, and the
      // client
      // would stay open until its idle timeout
      LOG.error("Failed to answer timed-out request {}, closing the client", request.uri(), e);
      Channel ch = channel;
      if (ch != null) {
        ch.close();
      }
    }
  }

  /**
   * Runs {@code task}, which answers a request on the server's behalf, on this client's event loop.
   *
   * <p>The client's idle timeout runs on that event loop too, and treats the client as idle once
   * {@link #currentRequest} is cleared. Answering from the server's event loop would clear it
   * before the response reaches the client channel, so the client's idle timeout could close the
   * client in between and the response would be lost. This is likely for a 504: both idle timeouts
   * count from about the moment the request was forwarded, so they fire together. On the client's
   * event loop, clearing the request and writing the response happen in one step, and the response
   * write counts as activity for the idle timeout.
   *
   * <p>Calls made from one thread run in the order they were made, so a 504 for a server idle
   * timeout is handled before the server's close that follows it.
   */
  private void onClientEventLoop(Runnable task) {
    Channel ch = channel;
    if (ch == null || ch.eventLoop().inEventLoop()) {
      task.run();
      return;
    }
    try {
      ch.eventLoop().execute(task);
    } catch (RejectedExecutionException e) {
      LOG.debug("Not answering on the server's behalf: event loop is shutting down", e);
    }
  }

  /**
   * After the proxy answered, on the server's behalf, a request the server never answered (with a
   * 502 or 504): wait for the client's next request, unless the client is still sending the body of
   * this one. The rest of that body cannot be parsed as a new request, so close the connection
   * after the response instead of keeping it alive.
   *
   * @param clientStillSendingBody whether the client was sending the request body when the proxy
   *     answered
   * @param keepAlive whether writing the response kept the connection open
   */
  private void afterAnsweringUnansweredRequest(boolean clientStillSendingBody, boolean keepAlive) {
    if (keepAlive && !clientStillSendingBody) {
      // The client sent the whole request, so it is already AWAITING_INITIAL: nothing to change.
      return;
    }
    become(DISCONNECT_REQUESTED);
    if (keepAlive) {
      disconnect();
    }
  }

  @Override
  protected void timedOut() {
    // idle timeout fired on the client channel. if we aren't waiting on a response from a server,
    // hang up
    ProxyToServerConnection serverConnection = currentServerConnection;
    boolean idle =
        serverConnection == null
            || isIdleBetweenRequests(serverConnection)
            // the server has read data as recently as the client: both sides are idle. Not while a
            // request awaits its response: an interim response (e.g. 100 Continue) makes the server
            // read recently, or in the same millisecond, without answering it. The server
            // connection's idle timeout answers 504 instead.
            || (currentRequest.get() == null && lastReadTime <= serverConnection.lastReadTime);
    // Checked after currentRequest, never before: respond() raises responsesInFlight and then
    // clears currentRequest, so in this order a cleared request is never seen without its response
    // in flight. A response on its way to the client channel is not idleness (#875).
    if (idle && responsesInFlight.get() == 0) {
      super.timedOut();
      recordConnectionTimedOut();
    }
  }

  /**
   * Whether this HTTP client is between requests: it is not sending a request, and no response to
   * its last request is still on the way. A stalled request or response is left to the server
   * connection's own idle timeout, which answers 504 or closes the client.
   *
   * <p>Timestamps alone cannot tell this: when the server never answered the last request (it
   * closed the connection and the client got a 502, or it timed out and the client got a 504), the
   * client has read more recently than the server forever (#53).
   */
  private boolean isIdleBetweenRequests(ProxyToServerConnection serverConnection) {
    return !isTunneling()
        // cleared once any response (including a 502 or 504) starts going to the client
        && currentRequest.get() == null
        // the client is not in the middle of sending a request body
        && !is(AWAITING_CHUNK)
        // the server is not in the middle of sending a response body
        && !serverConnection.is(AWAITING_CHUNK);
  }

  /** On disconnect of the client, disconnect all server connections. */
  @Override
  protected void disconnected() {
    super.disconnected();
    // the client may disconnect before the response arrives, in which case respond() never runs
    resetCurrentRequest();
    cancelAllRequestTimeouts();
    // A pooled connection is not tracked in serverConnectionsByHostAndPort, so drain this client's
    // queued writes explicitly before the connection can be handed to another client. The client
    // stops reading while a connection flow is in progress, so at most one connection can hold
    // writes queued by this client. The current connection may also be tracked in
    // serverConnectionsByHostAndPort below (non-pooled and CONNECT connections are), in which case
    // it is drained a second time there; that is harmless because both drains are client-scoped.
    ProxyToServerConnection current = currentServerConnection;
    if (current != null) {
      current.failPendingWritesFor(this);
    }
    // Responses can no longer be written; drop any leftover pairings so they cannot be
    // attributed to a future response on this connection.
    responseRequestIds.clear();
    boolean poolSharedMitm = proxyServer.isPoolSharedMitmConnections();
    boolean poolPerRequest = proxyServer.isPoolPerRequestInMitm();
    for (ProxyToServerConnection serverConnection : serverConnectionsByHostAndPort.values()) {
      boolean survives = poolSharedMitm && !poolPerRequest && serverConnection.isManagedByPool();
      if (survives) {
        // The connection is released to the pool below, so it survives this client: only the writes
        // queued by THIS client can be failed. Another client may have borrowed the connection
        // while it was still connecting and queued writes on it; those must survive so that
        // client's request is not truncated.
        serverConnection.failPendingWritesFor(this);
      } else {
        // This connection dies with the client, so nothing queued on it can ever be written;
        // release them all.
        serverConnection.failPendingWrites(new Exception("Client disconnected"));
      }
      // Phase 1: release pooled MITM connections back to the pool, unless a response to this client
      // is still on its way: it would go to the next client to borrow the connection. No other
      // client can hold the connection here: it goes back to the pool only now, not after a
      // response (it is MITM-pooled) nor after a short-circuited request.
      // Phase 2: connections are already in pool after each response, no release needed
      if (survives && serverConnection.hasRequestInFlightFor(this)) {
        // at once: a server that stalled may not read the pending output either
        serverConnection.close();
      } else if (survives) {
        serverConnection.releaseToPool();
      } else {
        serverConnection.disconnect();
      }
    }
    recordClientDisconnected();
  }

  /**
   * Called when this client starts waiting on a server connection's setup: either the connection's
   * {@link ConnectionFlow} is starting, or one of this client's writes was deferred on the
   * still-connecting connection ({@link ProxyToServerConnection#write(Object)}). Stops reading and
   * counts the wait, so that reading resumes exactly when this client's last wait on a connecting
   * server ends.
   */
  protected void serverConnectionFlowStarted(ProxyToServerConnection serverConnection) {
    stopReading();
    readGateHolds.incrementAndGet();
  }

  /**
   * If the {@link ProxyToServerConnection} completes its connection lifecycle successfully, this
   * method is called to let us know about it.
   */
  protected void serverConnectionSucceeded(
      ProxyToServerConnection serverConnection, boolean shouldForwardInitialRequest) {
    LOG.debug("Connection to server succeeded: {}", serverConnection.getRemoteAddress());
    resumeReadingIfNecessary();
    become(shouldForwardInitialRequest ? getCurrentState() : AWAITING_INITIAL);
    numberOfCurrentlyConnectedServers.incrementAndGet();
  }

  /**
   * If the {@link ProxyToServerConnection} fails to complete its connection lifecycle successfully,
   * this method is called to let us know about it.
   *
   * <p>After failing to connect to the server, one of two things can happen:
   *
   * <ol>
   *   <li>If the server was a chained proxy, we fall back to connecting to the ultimate endpoint
   *       directly.
   *   <li>If the server was the ultimate endpoint, we return a 502 Bad Gateway to the client.
   * </ol>
   *
   * @param serverConnection
   * @param lastStateBeforeFailure
   * @param cause what caused the failure
   * @return true if we're falling back to another chained proxy (or direct connection) and trying
   *     again
   */
  protected boolean serverConnectionFailed(
      ProxyToServerConnection serverConnection,
      ConnectionState lastStateBeforeFailure,
      Throwable cause) {
    resumeReadingIfNecessary();
    HttpRequest initialRequest = serverConnection.getInitialRequest();
    try {
      boolean retrying = serverConnection.connectionFailed(cause);
      if (retrying) {
        LOG.debug(
            "Failed to connect to upstream server or chained proxy. Retrying connection. Last state before failure: {}",
            lastStateBeforeFailure,
            cause);
        return true;
      } else {
        LOG.debug(
            "Connection to upstream server or chained proxy failed: {}.  Last state before failure: {}",
            serverConnection.getRemoteAddress(),
            lastStateBeforeFailure,
            cause);
        connectionFailedUnrecoverably(initialRequest, serverConnection);
        return false;
      }
    } catch (UnknownHostException uhe) {
      connectionFailedUnrecoverably(initialRequest, serverConnection);
      return false;
    }
  }

  private void connectionFailedUnrecoverably(
      HttpRequest initialRequest, ProxyToServerConnection serverConnection) {
    // the connection to the server failed, so disconnect the server and remove the
    // ProxyToServerConnection from the
    // map of open server connections
    serverConnection.failPendingWrites(new Exception("Connection to server failed"));
    serverConnection.disconnect();
    serverConnectionsByHostAndPort.remove(serverConnection.getServerHostAndPort());

    // A client that gave up on the request (its timeout is up) got a 504 or was closed instead: a
    // 502 now could overtake that 504, or follow it on a connection about to close
    boolean keepAlive =
        !serverConnection.initialRequestAbandonedBy(this) && writeBadGateway(initialRequest);

    // the failed server connection is dead: forget it, so the client's idle timeout can close the
    // client (it no longer waits for any server) and the dead connection isn't kept reachable
    if (currentServerConnection == serverConnection) {
      currentServerConnection = null;
    }
    if (keepAlive) {
      become(AWAITING_INITIAL);
    } else {
      become(DISCONNECT_REQUESTED);
    }
  }

  /**
   * Pauses reading from this client while a message it wrote is queued on a connection that is
   * still being established, and takes one read-gate hold for it. Used for every client that queues
   * a write, not only the one that started the connection flow: a pooled connection can be borrowed
   * while it is still connecting, and each client's reads must balance on their own.
   */
  void deferredWriteQueued() {
    stopReading();
    readGateHolds.incrementAndGet();
  }

  /** Releases one hold taken by {@link #deferredWriteQueued()}. */
  void deferredWriteFinished() {
    resumeReadingIfNecessary();
  }

  /** Releases one hold on this client's reads, resuming them once none is left. */
  private void resumeReadingIfNecessary() {
    if (readGateHolds.decrementAndGet() == 0) {
      LOG.debug("No connection setup is pending, resuming reading from client.");
      resumeReading();
    }
  }

  /* *************************************************************************
   * Other Lifecycle
   **************************************************************************/

  /**
   * On disconnect of the server, track that we have one fewer connected servers and then disconnect
   * the client if necessary.
   */
  protected void serverDisconnected(ProxyToServerConnection serverConnection) {
    numberOfCurrentlyConnectedServers.decrementAndGet();

    // for non-SSL connections, do not disconnect the client from the proxy, even if this was the
    // last server connection.
    // this allows clients to continue to use the open connection to the proxy to make future
    // requests. for SSL
    // connections, whether we are tunneling or MITMing, we need to disconnect the client because
    // there is always
    // exactly one ClientToProxyConnection per ProxyToServerConnection, and vice versa.
    if (isTunneling() || isMitming()) {
      disconnect();
      return;
    }

    // A connection that closes while saturated never reports becoming writable again, so reading
    // from the client must be resumed here or the next request on this keep-alive connection is
    // never read.
    resumeReadingIfNoServerSaturated(serverConnection);
  }

  /**
   * When the ClientToProxyConnection becomes saturated, stop reading on all associated
   * ProxyToServerConnections.
   */
  @Override
  protected synchronized void becameSaturated() {
    super.becameSaturated();
    recordConnectionSaturated();
    ProxyToServerConnection current = currentServerConnection;
    for (ProxyToServerConnection serverConnection : serverConnectionsByHostAndPort.values()) {
      synchronized (serverConnection) {
        if (isSaturated()) {
          serverConnection.stopReading();
        }
      }
    }
    if (current != null) {
      synchronized (current) {
        if (isSaturated()) {
          current.stopReading();
        }
      }
    }
  }

  /**
   * When the ClientToProxyConnection becomes writable, resume reading on all associated
   * ProxyToServerConnections.
   */
  @Override
  protected synchronized void becameWritable() {
    super.becameWritable();
    recordConnectionWritable();
    ProxyToServerConnection current = currentServerConnection;
    for (ProxyToServerConnection serverConnection : serverConnectionsByHostAndPort.values()) {
      synchronized (serverConnection) {
        if (!isSaturated()) {
          serverConnection.resumeReading();
        }
      }
    }
    if (current != null) {
      synchronized (current) {
        if (!isSaturated()) {
          current.resumeReading();
        }
      }
    }
  }

  /** When a server becomes saturated, we stop reading from the client. */
  protected synchronized void serverBecameSaturated(ProxyToServerConnection serverConnection) {
    if (serverConnection.isSaturated()) {
      LOG.info("Connection to server became saturated, stopping reading");
      stopReading();
    }
  }

  /**
   * When a server becomes writeable, we check to see if all servers are writeable and if they are,
   * we resume reading.
   */
  protected void serverBecameWriteable(ProxyToServerConnection serverConnection) {
    resumeReadingIfNoServerSaturated(serverConnection);
  }

  private synchronized void resumeReadingIfNoServerSaturated(
      ProxyToServerConnection serverConnection) {
    boolean anyServersSaturated = false;
    ProxyToServerConnection current = currentServerConnection;
    for (ProxyToServerConnection otherServerConnection : serverConnectionsByHostAndPort.values()) {
      if (isLiveAndSaturated(otherServerConnection)) {
        anyServersSaturated = true;
        break;
      }
    }
    if (!anyServersSaturated
        && current != null
        && current != serverConnection
        && isLiveAndSaturated(current)) {
      anyServersSaturated = true;
    }
    if (!anyServersSaturated) {
      LOG.info("All server connections writeable, resuming reading");
      resumeReading();
    }
  }

  /**
   * Closed connections stay in {@link #serverConnectionsByHostAndPort} for reuse, but their
   * channels never become writable again, so they must not keep the client from being read.
   */
  private static boolean isLiveAndSaturated(ProxyToServerConnection serverConnection) {
    return !serverConnection.is(DISCONNECTED)
        && !serverConnection.isConnecting()
        && serverConnection.isSaturated();
  }

  @Override
  protected void exceptionCaught(Throwable cause) {
    try {
      recordConnectionExceptionCaught(cause);
      if (cause instanceof IOException) {
        // IOExceptions are expected errors, for example when a browser is killed and aborts a
        // connection.
        // rather than flood the logs with stack traces for these expected exceptions, we log the
        // message at the
        // INFO level and the stack trace at the DEBUG level.
        LOG.info("An IOException occurred on ClientToProxyConnection: " + cause.getMessage());
        LOG.debug("An IOException occurred on ClientToProxyConnection", cause);
      } else if (cause instanceof RejectedExecutionException) {
        LOG.info(
            "An executor rejected a read or write operation on the ClientToProxyConnection (this is normal if the proxy is shutting down). Message: "
                + cause.getMessage());
        LOG.debug("A RejectedExecutionException occurred on ClientToProxyConnection", cause);
      } else {
        LOG.error("Caught an exception on ClientToProxyConnection", cause);
      }
    } finally {
      // always disconnect the client when an exception occurs on the channel
      disconnect();
    }
  }

  /* *************************************************************************
   * Connection Management
   **************************************************************************/

  /**
   * Initialize the {@link ChannelPipeline} for the client to proxy channel. LittleProxy acts like a
   * server here.
   *
   * <p>A {@link ChannelPipeline} invokes the read (Inbound) handlers in ascending ordering of the
   * list and then the write (Outbound) handlers in descending ordering.
   *
   * <p>Regarding the Javadoc of {@link HttpObjectAggregator} it's needed to have the {@link
   * HttpResponseEncoder} or {@link io.netty.handler.codec.http.HttpRequestEncoder} before the
   * {@link HttpObjectAggregator} in the {@link ChannelPipeline}.
   *
   * <p>If an {@link SslEngineSource} is provided, SSL encryption is enabled on the pipeline. When
   * the proxy protocol is enabled, the {@link HAProxyMessageDecoder} is added after the SSL handler
   * setup to ensure it is positioned before the {@link io.netty.handler.ssl.SslHandler} in the
   * inbound pipeline, so that the PROXY protocol header is decoded before the TLS handshake begins.
   *
   * @param pipeline the {@link ChannelPipeline} to configure
   * @param sslEngineSource the {@link SslEngineSource} for client-to-proxy encryption, or {@code
   *     null} if SSL is not enabled
   * @param authenticateClients whether to require client certificate authentication
   */
  private void initChannelPipeline(
      ChannelPipeline pipeline,
      @Nullable SslEngineSource sslEngineSource,
      boolean authenticateClients) {
    LOG.debug("Configuring ChannelPipeline");

    pipeline.addLast("bytesReadMonitor", bytesReadMonitor);
    pipeline.addLast("bytesWrittenMonitor", bytesWrittenMonitor);

    pipeline.addLast(HTTP_ENCODER_NAME, new HttpResponseEncoder());
    // We want to allow longer request lines, headers, and chunks
    // respectively.
    pipeline.addLast(
        HTTP_DECODER_NAME,
        new HttpRequestDecoder(
            proxyServer.getMaxInitialLineLength(),
            proxyServer.getMaxHeaderSize(),
            proxyServer.getMaxChunkSize()));

    // Enable aggregation for filtering if necessary; HttpFiltersSource.shouldBufferRequest()
    // decides per request whether it is actually buffered
    HttpFiltersSource filtersSource = proxyServer.getFiltersSource();
    int numberOfBytesToBuffer = filtersSource.getMaximumRequestBufferSizeInBytes();
    if (numberOfBytesToBuffer > 0) {
      requestBuffering =
          SelectiveRequestBuffering.addTo(pipeline, filtersSource, numberOfBytesToBuffer);
    }

    pipeline.addLast(HTTP_REQUEST_READ_MONITOR_NAME, requestReadMonitor);
    pipeline.addLast(HTTP_RESPONSE_WRITTEN_MONITOR_NAME, responseWrittenMonitor);

    pipeline.addLast("idle", new IdleStateHandler(0, 0, proxyServer.getIdleConnectionTimeout()));

    pipeline.addLast(MAIN_HANDLER_NAME, this);

    if (sslEngineSource != null) {
      LOG.debug("Enabling encryption of traffic from client to proxy");
      SSLEngine sslEngine = sslEngineSource.newSslEngine();
      recordClientSSLHandshakeStarted();
      encrypt(pipeline, sslEngine, authenticateClients)
          .addListener(
              future -> {
                if (future.isSuccess()) {
                  clientSslSession = sslEngine.getSession();
                  recordClientSSLHandshakeSucceeded();
                }
              });
    }

    if (isAcceptProxyProtocol()) {
      pipeline.addFirst(HTTP_PROXY_DECODER_NAME, new HAProxyMessageDecoder());
    }
  }

  private void removeHandlerIfPresent(String name) {
    removeHandlerIfPresent(channel.pipeline(), name);
  }

  /**
   * Is the proxy server set to accept a proxy protocol header
   *
   * @return True if the proxy server set to accept a proxy protocol header. False otherwise
   */
  boolean isAcceptProxyProtocol() {
    return proxyServer.isAcceptProxyProtocol();
  }

  /**
   * Is the proxy server set to send a proxy protocol header
   *
   * @return True if the proxy server set to send a proxy protocol header. False otherwise
   */
  boolean isSendProxyProtocol() {
    return proxyServer.isSendProxyProtocol();
  }

  /**
   * This method takes care of closing client to proxy and/or proxy to server connections after
   * finishing writing.
   */
  private void closeConnectionsAfterWriteIfNecessary(
      ProxyToServerConnection serverConnection,
      HttpRequest currentHttpRequest,
      HttpResponse currentHttpResponse,
      HttpObject httpObject) {
    boolean closeServerConnection =
        shouldCloseServerConnection(currentHttpRequest, currentHttpResponse, httpObject);
    boolean closeClientConnection =
        shouldCloseClientConnection(currentHttpRequest, currentHttpResponse, httpObject);

    if (closeServerConnection) {
      LOG.debug("Closing remote connection after writing to client");
      serverConnection.disconnect();
    }

    if (closeClientConnection) {
      LOG.debug("Closing connection to client after writes");
      disconnect();
    }
  }

  private void forceDisconnect(ProxyToServerConnection serverConnection) {
    LOG.debug("Forcing disconnect");
    serverConnection.disconnect();
    disconnect();
  }

  /** Determine whether the client connection should be closed. */
  private boolean shouldCloseClientConnection(
      HttpRequest req, HttpResponse res, HttpObject httpObject) {
    if (ProxyUtils.isChunked(res)) {
      // If the response is chunked, we want to return false unless it's
      // the last chunk. If it is the last chunk, then we want to pass
      // through to the same close semantics we'd otherwise use.
      if (httpObject != null) {
        if (!ProxyUtils.isLastChunk(httpObject)) {
          String uri = null;
          if (req != null) {
            uri = req.uri();
          }
          LOG.debug("Not closing client connection on middle chunk for {}", uri);
          return false;
        } else {
          LOG.debug("Handling last chunk. Using normal client connection closing rules.");
        }
      }
    }

    if (!HttpUtil.isKeepAlive(req)) {
      LOG.debug("Closing client connection since request is not keep alive: {}", req);
      // Here we simply want to close the connection because the
      // client itself has requested it be closed in the request.
      return true;
    }

    // ignore the response's keep-alive; we can keep this client connection open as long as the
    // client allows it.

    LOG.debug("Not closing client connection for request: {}", req);
    return false;
  }

  /**
   * Determines if the remote connection should be closed based on the request and response pair. If
   * the request is HTTP 1.0 with no keep-alive header, for example, the connection should be
   * closed.
   *
   * <p>This in part determines if we should close the connection. Here's the relevant section of
   * RFC 2616:
   *
   * <p>"HTTP/1.1 defines the "close" connection option for the sender to signal that the connection
   * will be closed after completion of the response. For example,
   *
   * <p>Connection: close
   *
   * <p>in either the request or the response header fields indicates that the connection SHOULD NOT
   * be considered "persistent" (section 8.1) after the current request/response is complete."
   *
   * @param req The request.
   * @param res The response.
   * @param msg The message.
   * @return Returns true if the connection should close.
   */
  private boolean shouldCloseServerConnection(HttpRequest req, HttpResponse res, HttpObject msg) {
    if (ProxyUtils.isChunked(res)) {
      // If the response is chunked, we want to return false unless it's
      // the last chunk. If it is the last chunk, then we want to pass
      // through to the same close semantics we'd otherwise use.
      if (msg != null) {
        if (!ProxyUtils.isLastChunk(msg)) {
          String uri = null;
          if (req != null) {
            uri = req.uri();
          }
          LOG.debug("Not closing server connection on middle chunk for {}", uri);
          return false;
        } else {
          LOG.debug("Handling last chunk. Using normal server connection closing rules.");
        }
      }
    }

    // ignore the request's keep-alive; we can keep this server connection open as long as the
    // server allows it.

    if (!HttpUtil.isKeepAlive(res)) {
      LOG.debug("Closing server connection since response is not keep alive: {}", res);
      // In this case, we want to honor the Connection: close header
      // from the remote server and close that connection. We don't
      // necessarily want to close the connection to the client, however
      // as it's possible it has other connections open.
      return true;
    }

    LOG.debug("Not closing server connection for response: {}", res);
    return false;
  }

  /* *************************************************************************
   * Authentication
   **************************************************************************/

  /**
   * Checks whether the given HttpRequest requires authentication.
   *
   * <p>If the request contains credentials, these are checked.
   *
   * <p>If authentication is still required, either because no credentials were provided or the
   * credentials were wrong, this writes a 407 response to the client.
   */
  private boolean authenticationRequired(HttpRequest request) {

    if (authenticated.get()) {
      return false;
    }

    final ProxyAuthenticator authenticator = proxyServer.getProxyAuthenticator();

    if (authenticator == null) return false;

    if (!request.headers().contains(HttpHeaderNames.PROXY_AUTHORIZATION)) {
      writeAuthenticationRequired(authenticator.getRealm());
      return true;
    }

    List<String> values = request.headers().getAll(HttpHeaderNames.PROXY_AUTHORIZATION);
    String fullValue = values.iterator().next();
    String value = StringUtils.substringAfter(fullValue, "Basic ").trim();

    String decodedValue = new String(Base64.getDecoder().decode(value), UTF_8);

    String userName = StringUtils.substringBefore(decodedValue, ":");
    String password = StringUtils.substringAfter(decodedValue, ":");
    if (!authenticator.authenticate(userName, password, request)) {
      writeAuthenticationRequired(authenticator.getRealm());
      return true;
    }
    clientDetails.setUserName(userName);

    LOG.debug("Got proxy authorization!");
    // We need to remove the header before sending the request on.
    request.headers().remove(HttpHeaderNames.PROXY_AUTHORIZATION);
    authenticated.set(true);
    return false;
  }

  private void writeAuthenticationRequired(String realm) {
    String body =
        "<!DOCTYPE HTML \"-//IETF//DTD HTML 2.0//EN\">\n"
            + "<html><head>\n"
            + "<title>407 Proxy Authentication Required</title>\n"
            + "</head><body>\n"
            + "<h1>Proxy Authentication Required</h1>\n"
            + "<p>This server could not verify that you\n"
            + "are authorized to access the document\n"
            + "requested.  Either you supplied the wrong\n"
            + "credentials (e.g., bad password), or your\n"
            + "browser doesn't understand how to supply\n"
            + "the credentials required.</p>\n"
            + "</body></html>\n";
    FullHttpResponse response =
        ProxyUtils.createFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.PROXY_AUTHENTICATION_REQUIRED, body);
    response.headers().set(HttpHeaderNames.DATE, dateHeaderValue());
    response
        .headers()
        .set(
            HttpHeaderNames.PROXY_AUTHENTICATE,
            "Basic realm=\"" + (realm == null ? "Restricted Files" : realm) + "\"");
    // Pair the 407 response with the current request's ID.
    if (currentClientRequestId != null) {
      responseRequestIds.put(response, currentClientRequestId);
    }
    write(response);
  }

  private String dateHeaderValue() {
    return LocalDateTime.now()
        .atZone(ZoneId.of("GMT"))
        .format(ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz"));
  }

  /* *************************************************************************
   * Request/Response Rewriting
   **************************************************************************/

  /** Copy the given {@link HttpRequest} verbatim. */
  @NonNull
  @CheckReturnValue
  private HttpRequest copy(HttpRequest original) {
    if (original instanceof FullHttpRequest) {
      return ((FullHttpRequest) original).copy();
    } else {
      HttpRequest request =
          new DefaultHttpRequest(original.protocolVersion(), original.method(), original.uri());
      request.headers().set(original.headers());
      return request;
    }
  }

  /**
   * Chunked encoding is an HTTP 1.1 feature, but sometimes we get a chunked response that reports
   * its HTTP version as 1.0. In this case, we change it to 1.1.
   */
  private void fixHttpVersionHeaderIfNecessary(HttpResponse httpResponse) {
    String te = httpResponse.headers().get(HttpHeaderNames.TRANSFER_ENCODING);
    if (StringUtils.isNotBlank(te) && te.equalsIgnoreCase(HttpHeaderValues.CHUNKED.toString())) {
      if (httpResponse.protocolVersion() != HttpVersion.HTTP_1_1) {
        LOG.debug("Fixing HTTP version.");
        httpResponse.setProtocolVersion(HttpVersion.HTTP_1_1);
      }
    }
  }

  /**
   * If and only if our proxy is not running in transparent mode, modify the request headers to
   * reflect that it was proxied.
   */
  private void modifyRequestHeadersToReflectProxying(HttpRequest httpRequest) {
    if (isNextHopOriginServer()) {
      /*
       * We are making the request to the origin server, so must modify
       * the 'absolute-URI' into the 'origin-form' as per RFC 7230
       * section 5.3.1.
       *
       * This must happen even for 'transparent' mode, otherwise the origin
       * server could infer that the request came via a proxy server.
       */
      LOG.debug("Modifying request for proxy chaining");
      // Strip host from uri
      String uri = httpRequest.uri();
      String adjustedUri = ProxyUtils.stripHost(uri);
      LOG.debug("Stripped host from uri: {}    yielding: {}", uri, adjustedUri);
      httpRequest.setUri(adjustedUri);
    }
    if (!proxyServer.isTransparent()) {
      LOG.debug("Modifying request headers for proxying");

      HttpHeaders headers = httpRequest.headers();

      // Remove sdch from encodings we accept since we can't decode it.
      ProxyUtils.removeSdchEncoding(headers);
      // Classify before switchProxyConnectionHeader, so the request counts as a WebSocket handshake
      // here exactly when it did for the connection pool decision in doReadHTTPInitial. Otherwise a
      // "Proxy-Connection: Upgrade" header could upgrade a pooled connection shared with others.
      boolean isSwitchingToWebSocketProtocol =
          ProxyUtils.isSwitchingToWebSocketProtocol(httpRequest);
      switchProxyConnectionHeader(headers);
      stripConnectionTokens(headers);

      stripHopByHopHeaders(headers);

      // Upgrade and Connection are hop-by-hop headers, but the origin server only accepts a
      // WebSocket handshake if both are present. Re-add them after the general stripping (the
      // response side does the same for the 101 Switching Protocols response).
      if (isSwitchingToWebSocketProtocol) {
        headers.set(HttpHeaderNames.UPGRADE, "websocket");
        headers.set(HttpHeaderNames.CONNECTION, "Upgrade");
      }

      // If we're forwarding to an upstream proxy that requires authentication, add the credentials
      if (shouldPreserveProxyAuthorizationForUpstream()) {
        addUpstreamProxyAuthorization(headers);
      }

      ProxyUtils.addVia(httpRequest, proxyServer.getProxyAlias());
    }
  }

  /**
   * Checks if we should preserve Proxy-Authorization headers for upstream proxy authentication.
   *
   * @return true if we're forwarding to an upstream proxy that requires authentication
   */
  boolean shouldPreserveProxyAuthorizationForUpstream() {
    if (!currentServerConnection.hasUpstreamChainedProxy()) {
      return false;
    }

    ChainedProxy chainedProxy = currentServerConnection.getChainedProxy();
    if (chainedProxy == null) {
      return false;
    }

    // Only preserve for HTTP proxies (not SOCKS)
    if (chainedProxy.getChainedProxyType() != ChainedProxyType.HTTP) {
      return false;
    }

    // Check if the upstream proxy requires authentication
    return chainedProxy.getUsername() != null && chainedProxy.getPassword() != null;
  }

  /**
   * Handles upstream proxy 407 (Proxy Authentication Required) responses. This method checks if the
   * response is a 407 from an upstream proxy and handles the authentication challenge
   * appropriately.
   *
   * @param httpResponse the response from the upstream proxy
   * @return true if this is an upstream proxy 407 that should be handled, false otherwise
   */
  boolean handleUpstreamProxyAuthenticationRequired(HttpResponse httpResponse) {
    // Check if this is a 407 response
    if (httpResponse.status() != HttpResponseStatus.PROXY_AUTHENTICATION_REQUIRED) {
      return false;
    }

    // Check if we have an upstream chained proxy
    if (!currentServerConnection.hasUpstreamChainedProxy()) {
      return false;
    }

    ChainedProxy chainedProxy = currentServerConnection.getChainedProxy();
    if (chainedProxy == null) {
      return false;
    }

    // Only handle for HTTP proxies
    if (chainedProxy.getChainedProxyType() != ChainedProxyType.HTTP) {
      return false;
    }

    // Check if the upstream proxy requires authentication
    if (chainedProxy.getUsername() == null || chainedProxy.getPassword() == null) {
      // Upstream proxy doesn't have credentials configured, pass the 407 to client
      return false;
    }

    // This is an upstream proxy 407 that we can handle
    LOG.debug("Received 407 from upstream proxy, will retry with authentication");

    // We need to retry the request with proper authentication
    // This would require more complex logic to retry the request
    // For now, we'll pass the 407 to the client as the current architecture
    // doesn't easily support retrying requests

    return true;
  }

  /**
   * Adds Proxy-Authorization header for upstream proxy authentication.
   *
   * @param headers the headers to modify
   */
  void addUpstreamProxyAuthorization(HttpHeaders headers) {
    ChainedProxy chainedProxy = currentServerConnection.getChainedProxy();
    if (chainedProxy != null) {
      String username = chainedProxy.getUsername();
      String password = chainedProxy.getPassword();

      if (username != null && password != null) {
        String credentials = username + ":" + password;
        String base64Credentials = Base64.getEncoder().encodeToString(credentials.getBytes(UTF_8));
        String authHeader = "Basic " + base64Credentials;

        headers.set(HttpHeaderNames.PROXY_AUTHORIZATION, authHeader);
      }
    }
  }

  private boolean isNextHopOriginServer() {
    // If there is no upstream chained proxy, the next hop must be the origin server.
    if (!currentServerConnection.hasUpstreamChainedProxy()) {
      return true;
    }

    /*
     * Upstream SOCKS proxies are a special case because they do not
     * parse or modify the HTTP request in any way. If the upstream
     * chained proxy is a SOCKS proxy, we should treat it as if we
     * are connecting directly to the origin server.
     */
    switch (currentServerConnection.getChainedProxyType()) {
      case HTTP:
        return false;
      case SOCKS4:
      case SOCKS5:
        return true;
      default:
        LOG.warn(
            "Assuming upstream chained proxy of unknown type "
                + currentServerConnection.getChainedProxyType()
                + " should not be treated as an origin server");
        return false;
    }
  }

  /**
   * If and only if our proxy is not running in transparent mode, modify the response headers to
   * reflect that it was proxied.
   */
  private void modifyResponseHeadersToReflectProxying(HttpResponse httpResponse) {
    if (!proxyServer.isTransparent()) {
      HttpHeaders headers = httpResponse.headers();

      stripConnectionTokens(headers);
      stripHopByHopHeaders(headers);
      ProxyUtils.addVia(httpResponse, proxyServer.getProxyAlias());

      /*
       * RFC2616 Section 14.18
       *
       * A received message that does not have a Date header field MUST be
       * assigned one by the recipient if the message will be cached by
       * that recipient or gatewayed via a protocol which requires a Date.
       */
      if (!headers.contains(HttpHeaderNames.DATE)) {
        headers.set(HttpHeaderNames.DATE, dateHeaderValue());
      }
    }
  }

  /**
   * Switch the de-facto standard "Proxy-Connection" header to "Connection" when we pass it along to
   * the remote host. This is largely undocumented but seems to be what most browsers and servers
   * expect.
   *
   * @param headers The headers to modify
   */
  private void switchProxyConnectionHeader(HttpHeaders headers) {
    String proxyConnectionKey = "Proxy-Connection";
    if (headers.contains(proxyConnectionKey)) {
      String header = headers.get(proxyConnectionKey);
      headers.remove(proxyConnectionKey);
      headers.set(HttpHeaderNames.CONNECTION, header);
    }
  }

  /**
   * RFC2616 Section 14.10
   *
   * <p>HTTP/1.1 proxies MUST parse the Connection header field before a message is forwarded and,
   * for each connection-token in this field, remove any header field(s) from the message with the
   * same name as the connection-token.
   *
   * @param headers The headers to modify
   */
  private void stripConnectionTokens(HttpHeaders headers) {
    if (headers.contains(HttpHeaderNames.CONNECTION)) {
      for (String headerValue : headers.getAll(HttpHeaderNames.CONNECTION)) {
        for (String connectionToken : ProxyUtils.splitCommaSeparatedHeaderValues(headerValue)) {
          // do not strip out the Transfer-Encoding header if it is specified in the Connection
          // header, since LittleProxy does not
          // normally modify the Transfer-Encoding of the message.
          if (!HttpHeaderNames.TRANSFER_ENCODING
              .toString()
              .equals(connectionToken.toLowerCase(Locale.US))) {
            headers.remove(connectionToken);
          }
        }
      }
    }
  }

  /**
   * Removes all headers that should not be forwarded. See RFC 2616 13.5.1 End-to-end and Hop-by-hop
   * Headers.
   *
   * @param headers The headers to modify
   */
  void stripHopByHopHeaders(HttpHeaders headers) {
    ProxyUtils.stripHopByHopHeaders(headers);
  }

  /* *************************************************************************
   * Miscellaneous
   **************************************************************************/

  /**
   * Tells the client that something went wrong trying to proxy its request. If the Bad Gateway is a
   * response to an HTTP HEAD request, the response will contain no body, but the Content-Length
   * header will be set to the value it would have been if this 502 Bad Gateway were in response to
   * a GET.
   *
   * @param httpRequest the HttpRequest that is resulting in the Bad Gateway response
   * @return true if the connection will be kept open, or false if it will be disconnected
   */
  private boolean writeBadGateway(HttpRequest httpRequest) {
    String body = "Bad Gateway: " + httpRequest.uri();
    FullHttpResponse response =
        ProxyUtils.createFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_GATEWAY, body);

    if (ProxyUtils.isHEAD(httpRequest)) {
      // don't allow any body content in response to a HEAD request
      response.content().clear();
    }

    return respondWithShortCircuitResponse(response);
  }

  /**
   * Tells the client that the request was malformed or erroneous. If the Bad Request is a response
   * to an HTTP HEAD request, the response will contain no body, but the Content-Length header will
   * be set to the value it would have been if this Bad Request were in response to a GET.
   *
   * @return true if the connection will be kept open, or false if it will be disconnected
   */
  private boolean writeBadRequest(HttpRequest httpRequest) {
    String body = "Bad Request to URI: " + httpRequest.uri();
    FullHttpResponse response =
        ProxyUtils.createFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST, body);

    if (ProxyUtils.isHEAD(httpRequest)) {
      // don't allow any body content in response to a HEAD request
      response.content().clear();
    }

    return respondWithShortCircuitResponse(response);
  }

  /**
   * Tells the client that the connection to the server, or possibly to some intermediary service
   * (such as DNS), timed out. If the Gateway Timeout is a response to an HTTP HEAD request, the
   * response will contain no body, but the Content-Length header will be set to the value it would
   * have been if this 504 Gateway Timeout were in response to a GET.
   *
   * @param httpRequest the HttpRequest that is resulting in the Gateway Timeout response
   * @return true if the connection will be kept open, or false if it will be disconnected
   */
  private boolean writeGatewayTimeout(HttpRequest httpRequest) {
    return respondWithShortCircuitResponse(createGatewayTimeout(httpRequest));
  }

  private static FullHttpResponse createGatewayTimeout(HttpRequest httpRequest) {
    String body = "Gateway Timeout";
    FullHttpResponse response =
        ProxyUtils.createFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.GATEWAY_TIMEOUT, body);

    if (ProxyUtils.isHEAD(httpRequest)) {
      // don't allow any body content in response to a HEAD request
      response.content().clear();
    }
    return response;
  }

  /**
   * Responds to the client with the specified "short-circuit" response. The response will be sent
   * through the {@link HttpFilters#proxyToClientResponse(HttpObject)} filter method before writing
   * it to the client. The client will not be disconnected, unless the response includes a
   * "Connection: close" header, or the filter returns a null HttpResponse (in which case no
   * response will be written to the client and the connection will be disconnected immediately). If
   * the response is not a Bad Gateway or Gateway Timeout response, the response's headers will be
   * modified to reflect proxying, including adding a Via header, Date header, etc.
   *
   * @param httpResponse the response to return to the client
   * @return true if the connection will be kept open, or false if it will be disconnected.
   */
  private boolean respondWithShortCircuitResponse(HttpResponse httpResponse) {
    // we are sending a response to the client, so we are done handling this request
    resetCurrentRequest();
    RequestTimeout answeredTimeout = latestRequestTimeout;

    // allow short-circuit messages to close the connection. normally the Connection header would be
    // stripped when modifying
    // the message for proxying, so save the keep-alive status before the modifications are made.
    boolean isKeepAlive = HttpUtil.isKeepAlive(httpResponse);

    HttpResponse filteredResponse =
        (HttpResponse) currentFilters.proxyToClientResponse(httpResponse);
    if (filteredResponse == null) {
      disconnect();
      return false;
    }

    // if the response is not a Bad Gateway or Gateway Timeout, modify the headers "as if" the
    // short-circuit response were proxied
    int statusCode = filteredResponse.status().code();
    if (statusCode != HttpResponseStatus.BAD_GATEWAY.code()
        && statusCode != HttpResponseStatus.GATEWAY_TIMEOUT.code()) {

      // Handle upstream proxy authentication challenges
      if (handleUpstreamProxyAuthenticationRequired(filteredResponse)) {
        // This is a 407 from upstream proxy that we can handle
        // For now, we'll modify the response to indicate we're handling it
        // In a more complete implementation, we would retry the request with auth
        LOG.debug("Handling upstream proxy 407 response");
      }

      modifyResponseHeadersToReflectProxying(filteredResponse);
    }

    // restore the keep alive status, if it was overwritten when modifying headers for proxying
    HttpUtil.setKeepAlive(filteredResponse, isKeepAlive);

    // Pair the written response with the current request's ID so the response written monitor
    // reports it (short-circuit responses answer the request most recently read).
    if (currentClientRequestId != null) {
      responseRequestIds.put(filteredResponse, currentClientRequestId);
    }

    write(filteredResponse)
        .addListener(
            l -> {
              requestAnswered();
              if (l.isSuccess()) {
                completeRequestTimeout(answeredTimeout);
              }
            });

    if (ProxyUtils.isLastChunk(filteredResponse)) {
      writeEmptyBuffer();
    }

    if (!HttpUtil.isKeepAlive(filteredResponse)) {
      disconnect();
      return false;
    }

    return true;
  }

  /**
   * Identify the host and port for a request.
   *
   * <p>A MITM'd request goes to the {@code CONNECT} target rather than to its {@code Host} header:
   * clients omit the default port from the header, so it would not match the key of the server
   * connection the {@code CONNECT} set up (#856).
   */
  @NonNull
  @CheckReturnValue
  String identifyHostAndPort(@NonNull HttpRequest httpRequest) {
    String connectHostAndPort = mitmHostAndPort.get();
    if (connectHostAndPort != null) {
      return connectHostAndPort;
    }
    String hostAndPort = ProxyUtils.parseHostAndPort(httpRequest);
    if (StringUtils.isBlank(hostAndPort)) {
      List<String> hosts = httpRequest.headers().getAll(HttpHeaderNames.HOST);
      if (hosts != null && !hosts.isEmpty()) {
        hostAndPort = hosts.get(0);
      }
    }

    return hostAndPort;
  }

  /**
   * Write an empty buffer at the end of a chunked transfer. We need to do this to handle the way
   * Netty creates HttpChunks from responses that aren't in fact chunked from the remote server
   * using Transfer-Encoding: chunked. Netty turns these into pseudo-chunked responses in cases
   * where the response would otherwise fill up too much memory or where the length of the response
   * body is unknown. This is handy because it means we can start streaming response bodies back to
   * the client without reading the entire response. The problem is that in these pseudo-cases the
   * last chunk is encoded to null, and this thwarts normal ChannelFutures from propagating
   * operationComplete events on writes to appropriate channel listeners. We work around this by
   * writing an empty buffer in those cases and using the empty buffer's future instead to handle
   * any operations we need to when responses are fully written back to clients.
   */
  private void writeEmptyBuffer() {
    write(Unpooled.EMPTY_BUFFER);
  }

  public boolean isMitming() {
    return mitmHostAndPort.get() != null;
  }

  /** A client connection MITMs a single {@code CONNECT} target, the first one set. */
  void startMitming(String connectHostAndPort) {
    if (!mitmHostAndPort.compareAndSet(null, connectHostAndPort)) {
      LOG.debug(
          "Already MITMing {}, ignoring CONNECT to {}", mitmHostAndPort.get(), connectHostAndPort);
    }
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
          FlowContext flowContext = flowContext();
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            tracker.bytesReceivedFromClient(flowContext, numberOfBytes);
          }
        }
      };

  private final RequestReadMonitor requestReadMonitor =
      new RequestReadMonitor() {
        @Override
        protected void requestRead(HttpRequest httpRequest) {
          recordClientConnected();
          // Only generate an ID when there is a tracker to consume it: ID generation is not free
          // (monotonic ULID) and must not burden the hot path of proxies without trackers.
          String requestId =
              proxyServer.getActivityTrackers().isEmpty()
                  ? null
                  : UlidCreator.getMonotonicUlid().toString();
          currentClientRequestId = requestId;
          FlowContext flowContext = flowContext();
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            try {
              tracker.requestReceivedFromClient(flowContext, httpRequest, requestId);
            } catch (Exception e) {
              LOG.error("Unable to requestReceivedFromClient", e);
            }
          }
        }
      };

  private final BytesWrittenMonitor bytesWrittenMonitor =
      new BytesWrittenMonitor() {
        @Override
        protected void bytesWritten(int numberOfBytes) {
          FlowContext flowContext = flowContext();
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            tracker.bytesSentToClient(flowContext, numberOfBytes);
          }
        }
      };

  private final ResponseWrittenMonitor responseWrittenMonitor =
      new ResponseWrittenMonitor() {
        @Override
        protected void responseWritten(HttpResponse httpResponse) {
          // Look up the ID by the identity of the very object being written; fall back to the
          // most recent request's ID for responses the proxy itself generates (short-circuit,
          // CONNECT, 407), which answer the request most recently read.
          String requestId = responseRequestIds.remove(httpResponse);
          if (requestId == null) {
            requestId = currentClientRequestId;
          }
          FlowContext flowContext = flowContext();
          for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
            try {
              tracker.responseSentToClient(flowContext, httpResponse, requestId);
            } catch (Exception e) {
              LOG.error("Unable to responseSentToClient", e);
            }
          }
        }
      };

  private void recordClientConnected() {
    if (!clientConnectedRecorded.compareAndSet(
        CLIENT_CONNECTED_NOT_YET_RECORDED, CLIENT_CONNECTED_RECORDED)) {
      return;
    }
    try {
      FlowContext flowContext = flowContext();
      // Resolve via FlowContext so ClientDetails (used for chained-proxy routing) sees the real
      // client IP, not the TCP peer.
      clientDetails.setClientAddress(flowContext.getClientAddress());
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.clientConnected(flowContext);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordClientConnected", e);
    }
  }

  private void recordClientSSLHandshakeStarted() {
    try {
      FlowContext flowContext = flowContext();
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.clientSSLHandshakeStarted(flowContext);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordClientSSLHandshakeStarted", e);
    }
  }

  private void recordClientSSLHandshakeSucceeded() {
    try {
      FlowContext flowContext = flowContext();
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.clientSSLHandshakeSucceeded(flowContext, clientSslSession);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordClientSSLHandshakeSucceeded", e);
    }
  }

  void recordClientMitmHandshakeFailed(
      ProxyToServerConnection serverConnection, HttpRequest connectRequest, Throwable cause) {
    LOG.debug("Client failed the MITM TLS handshake for {}", connectRequest.uri(), cause);
    FullFlowContext flowContext = flowContextForServerConnection(serverConnection);
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      // Isolate trackers: one that throws must not keep the others (which may decide whether to
      // MITM this server next time) from learning about the failure.
      try {
        tracker.clientMitmHandshakeFailed(flowContext, connectRequest, cause);
      } catch (Exception e) {
        LOG.error("Unable to recordClientMitmHandshakeFailed", e);
      }
    }
  }

  private void recordClientDisconnected() {
    // Ensure clientConnected was reported before clientDisconnected, even for silent connections
    // (guarded).
    recordClientConnected();
    FlowContext flowContext = flowContext();
    for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
      try {
        tracker.clientDisconnected(flowContext, clientSslSession);
      } catch (Exception e) {
        LOG.error("Unable to recordClientDisconnected", e);
      }
    }
  }

  private void recordConnectionSaturated() {
    try {
      FlowContext flowContext = flowContext();
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.connectionSaturated(flowContext);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordConnectionSaturated", e);
    }
  }

  private void recordConnectionWritable() {
    try {
      FlowContext flowContext = flowContext();
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.connectionWritable(flowContext);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordConnectionWritable", e);
    }
  }

  private void recordConnectionTimedOut() {
    try {
      FlowContext flowContext = flowContext();
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.connectionTimedOut(flowContext);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordConnectionTimedOut", e);
    }
  }

  private void recordConnectionExceptionCaught(Throwable cause) {
    try {
      FlowContext flowContext = flowContext();
      for (ActivityTracker tracker : proxyServer.getActivityTrackers()) {
        tracker.connectionExceptionCaught(flowContext, cause);
      }
    } catch (Exception e) {
      LOG.error("Unable to recordConnectionExceptionCaught", e);
    }
  }

  @Nullable
  public InetSocketAddress getClientAddress() {
    return ofNullable(channel)
        .map(c -> c.remoteAddress())
        .filter(InetSocketAddress.class::isInstance)
        .map(InetSocketAddress.class::cast)
        .orElse(null);
  }

  FlowContext flowContext() {
    FlowContext cached = clientFlowContext;
    if (currentServerConnection != null && !(cached instanceof FullFlowContext)) {
      cached = flowContextForServerConnection(currentServerConnection);
    }
    return cached;
  }

  FullFlowContext flowContextForServerConnection(ProxyToServerConnection serverConnection) {
    return serverFlowContexts.computeIfAbsent(
        serverConnection, sc -> new FullFlowContext(this, sc));
  }

  void clearFlowContextForServerConnection(ProxyToServerConnection serverConnection) {
    serverFlowContexts.remove(serverConnection);
  }

  public @Nullable HAProxyMessage getHaProxyMessage() {
    return haProxyMessage;
  }

  public ClientDetails getClientDetails() {
    return clientDetails;
  }

  /**
   * Gets the authenticated status of this connection.
   *
   * @return the authenticated status
   */
  public AtomicBoolean getAuthenticated() {
    return authenticated;
  }
}
