package org.littleshoot.proxy.impl;

import static org.littleshoot.proxy.impl.ConnectionState.*;

import com.github.f4b6a3.ulid.UlidCreator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.http.*;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.traffic.AbstractTrafficShapingHandler;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCounted;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLEngine;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.HttpFilters;

/**
 * Base class for objects that represent a connection to/from our proxy.
 *
 * <p>A ProxyConnection models a bidirectional message flow on top of a Netty {@link Channel}.
 *
 * <p>The {@link #read(Object)} method is called whenever a new message arrives on the underlying
 * socket.
 *
 * <p>The {@link #write(Object)} method can be called by anyone wanting to write data out of the
 * connection.
 *
 * <p>ProxyConnection has a lifecycle and its current state within that lifecycle is recorded as a
 * {@link ConnectionState}. The allowed states and transitions vary a little depending on the
 * concrete implementation of ProxyConnection. However, all ProxyConnections share the following
 * lifecycle events:
 *
 * <ul>
 *   <li>{@link #connected()} - Once the underlying channel is active, the ProxyConnection is
 *       considered connected and moves into {@link ConnectionState#AWAITING_INITIAL}. The Channel
 *       is recorded at this time for later referencing.
 *   <li>{@link #disconnected()} - When the underlying channel goes inactive, the ProxyConnection
 *       moves into {@link ConnectionState#DISCONNECTED}
 *   <li>{@link #becameWritable()} - When the underlying channel becomes writeable, this callback is
 *       invoked.
 * </ul>
 *
 * <p>By default, incoming data on the underlying channel is automatically read and passed to the
 * {@link #read(Object)} method. Reading can be stopped and resumed using {@link #stopReading()} and
 * {@link #resumeReading()}.
 *
 * @param <I> the type of "initial" message. This will be either {@link HttpResponse} or {@link
 *     HttpRequest}.
 */
@NullMarked
abstract class ProxyConnection<I extends HttpObject> extends SimpleChannelInboundHandler<Object> {
  protected final ProxyConnectionLogger LOG = new ProxyConnectionLogger(this);

  protected final DefaultHttpProxyServer proxyServer;
  protected final boolean runsAsSslClient;

  @Nullable protected volatile ChannelHandlerContext ctx;

  @Nullable protected volatile Channel channel;

  private volatile ConnectionState currentState;
  protected volatile boolean tunneling;
  protected volatile long lastReadTime;

  /**
   * Whether the last call was {@link #resumeReading()} (true) or {@link #stopReading()} (false).
   * The channel's auto-read setting is updated on its event loop to match the latest value.
   */
  private volatile boolean readingRequested = true;

  /** If using encryption, this holds our {@link SSLEngine}. */
  @Nullable protected volatile SSLEngine sslEngine;

  private final String connectionId;

  /**
   * Construct a new ProxyConnection.
   *
   * @param initialState the state in which this connection starts out
   * @param proxyServer the {@link DefaultHttpProxyServer} in which we're running
   * @param runsAsSslClient determines whether this connection acts as an SSL client or server
   *     (determines who does the handshake)
   */
  protected ProxyConnection(
      ConnectionState initialState, DefaultHttpProxyServer proxyServer, boolean runsAsSslClient) {
    this.connectionId = UlidCreator.getMonotonicUlid().toString();
    become(initialState);
    this.proxyServer = proxyServer;
    this.runsAsSslClient = runsAsSslClient;
  }

  /** The current target authority ({@code host[:port]}), if known; never a request URI or body. */
  @Nullable
  protected String getLogTarget() {
    return null;
  }

  /** Which side of the proxy this connection is on, for log messages. */
  protected String getLogSide() {
    return "client";
  }

  public String getId() {
    return connectionId;
  }

  /*
   * *************************************************************************
   * Reading
   **************************************************************************/

  /** Read is invoked automatically by Netty as messages arrive at the socket. */
  protected void read(Object msg) {
    LOG.debug("Reading: {}", msg);

    lastReadTime = System.currentTimeMillis();

    if (tunneling) {
      // In tunneling mode, this connection is simply shoveling bytes
      readRaw((ByteBuf) msg);
    } else if (msg instanceof HAProxyMessage) {
      readHAProxyMessage((HAProxyMessage) msg);
    } else if (msg instanceof HttpObject) {
      // If not tunneling, then we are always dealing with HttpObjects.
      readHTTP((HttpObject) msg);
    } else if (msg instanceof ByteBuf) {
      readRaw((ByteBuf) msg);
    } else {
      throw new UnsupportedOperationException(
          "Unsupported message type: " + msg.getClass().getName());
    }
  }

  /**
   * Read an {@link HAProxyMessage}
   *
   * @param msg {@link HAProxyMessage}
   */
  protected abstract void readHAProxyMessage(HAProxyMessage msg);

  /** Handles reading {@link HttpObject}s. */
  @SuppressWarnings("unchecked")
  private void readHTTP(HttpObject httpObject) {
    ConnectionState nextState = getCurrentState();
    switch (getCurrentState()) {
      case AWAITING_INITIAL:
        if (httpObject instanceof HttpMessage) {
          nextState = readHTTPInitial((I) httpObject);
        } else {
          // Similar to the AWAITING_PROXY_AUTHENTICATION case below, we may enter an
          // AWAITING_INITIAL
          // state if the proxy responded to an earlier request with a 502 or 504
          // response, or a short-circuit
          // response from a filter. The client may have sent some chunked HttpContent
          // associated with the request
          // after the short-circuit response was sent. We can safely drop them.
          LOG.debug(
              "Dropping message because HTTP object was not an HttpMessage. HTTP object may be orphaned content from a short-circuited response. Message: {}",
              httpObject);
        }
        break;
      case AWAITING_CHUNK:
        HttpContent chunk = (HttpContent) httpObject;
        readHTTPChunk(chunk);
        nextState = ProxyUtils.isLastChunk(chunk) ? AWAITING_INITIAL : AWAITING_CHUNK;
        break;
      case AWAITING_PROXY_AUTHENTICATION:
        if (httpObject instanceof HttpRequest) {
          // Once we get an HttpRequest, try to process it as usual
          nextState = readHTTPInitial((I) httpObject);
        } else {
          // Anything that's not an HttpRequest that came in while
          // we're pending authentication gets dropped on the floor. This
          // can happen if the connected host already sent us some chunks
          // (e.g. from a POST) after an initial request that turned out
          // to require authentication.
        }
        break;
      case CONNECTING:
        LOG.warn(
            "Attempted to read from connection that's in the process of connecting.  This shouldn't happen.");
        break;
      case NEGOTIATING_CONNECT:
        LOG.debug(
            "Attempted to read from connection that's in the process of negotiating an HTTP CONNECT.  This is probably the LastHttpContent of a chunked CONNECT.");
        break;
      case AWAITING_CONNECT_OK:
        LOG.warn("AWAITING_CONNECT_OK should have been handled by ProxyToServerConnection.read()");
        break;
      case HANDSHAKING:
        LOG.warn(
            "Attempted to read from connection that's in the process of handshaking.  This shouldn't happen.",
            channel);
        break;
      case DISCONNECT_REQUESTED:
      case DISCONNECTED:
        LOG.info("Ignoring message since the connection is closed or about to close");
        break;
    }
    become(nextState);
  }

  /**
   * Implement this to handle reading the initial object (e.g. {@link HttpRequest} or {@link
   * HttpResponse}).
   */
  abstract ConnectionState readHTTPInitial(I httpObject);

  /** Implement this to handle reading a chunk in a chunked transfer. */
  protected abstract void readHTTPChunk(HttpContent chunk);

  /** Implement this to handle reading a raw buffer as they are used in HTTP tunneling. */
  protected abstract void readRaw(ByteBuf buf);

  /*
   * *************************************************************************
   * Writing
   **************************************************************************/

  /** This method is called by users of the ProxyConnection to send stuff out over the socket. */
  ChannelFuture write(Object msg) {
    if (msg instanceof ReferenceCounted) {
      LOG.debug("Retaining reference counted message");
      ((ReferenceCounted) msg).retain();
    }

    return doWrite(msg);
  }

  ChannelFuture doWrite(Object msg) {
    LOG.debug("Writing: {}", msg);

    try {
      if (msg instanceof HttpObject) {
        return writeHttp((HttpObject) msg);
      } else {
        return writeRaw((ByteBuf) msg);
      }
    } finally {
      LOG.debug("Wrote: {}", msg);
    }
  }

  /** Writes HttpObjects to the connection asynchronously. */
  protected ChannelFuture writeHttp(HttpObject httpObject) {
    if (ProxyUtils.isLastChunk(httpObject)) {
      // Keep the empty buffer that flushes the chunked transfer, but report the content's own write
      // as well: the marker only flushes, so an outbound handler that rejects the content while
      // accepting the marker would otherwise be reported to our callers as a successful write.
      ChannelFuture contentFuture = channel.write(httpObject);
      LOG.debug("Writing an empty buffer to signal the end of our chunked transfer");
      ChannelFuture flushFuture = writeToChannel(Unpooled.EMPTY_BUFFER);
      ChannelPromise result = channel.newPromise();
      // Writes on one channel normally complete in order, but the result must not rely on it:
      // succeed only after both writes have succeeded, and fail on the first failure.
      AtomicInteger pendingWrites = new AtomicInteger(2);
      contentFuture.addListener(future -> completeCompositeWrite(future, result, pendingWrites));
      flushFuture.addListener(future -> completeCompositeWrite(future, result, pendingWrites));
      return result;
    } else {
      return writeToChannel(httpObject);
    }
  }

  /**
   * Completes the composite promise of a {@link LastHttpContent} write once both of its futures
   * have succeeded, or fails it with the first failure.
   */
  private static void completeCompositeWrite(
      Future<?> future, ChannelPromise result, AtomicInteger pendingWrites) {
    if (!future.isSuccess()) {
      result.tryFailure(future.cause());
    } else if (pendingWrites.decrementAndGet() == 0) {
      result.trySuccess(null);
    }
  }

  /** Writes raw buffers to the connection. */
  protected ChannelFuture writeRaw(ByteBuf buf) {
    return writeToChannel(buf);
  }

  protected ChannelFuture writeToChannel(final Object msg) {
    return channel
        .writeAndFlush(msg)
        .addListener(
            l -> {
              if (!l.isSuccess()) {
                LOG.debug("writeToChannel failed sending message {}", msg, l.cause());
              }
            });
  }

  /*
   * *************************************************************************
   * Lifecycle
   **************************************************************************/

  /**
   * This method is called as soon as the underlying {@link Channel} is connected. Note that for
   * proxies with complex {@link ConnectionFlow}s that include SSL handshaking and other such
   * things, just because the {@link Channel} is connected doesn't mean that our connection is fully
   * established.
   */
  protected void connected() {
    LOG.debug("Connected");
  }

  /** This method is called as soon as the underlying {@link Channel} becomes disconnected. */
  protected void disconnected() {
    become(DISCONNECTED);
    LOG.debug("Disconnected");
  }

  /** This method is called when the underlying {@link Channel} times out due to an idle timeout. */
  protected void timedOut() {
    disconnect();
  }

  /**
   * Enables tunneling on this connection by dropping the HTTP related encoders and decoders, as
   * well as idle timers.
   *
   * <p>Note - the work is done on the {@link ChannelHandlerContext}'s executor because {@link
   * ChannelPipeline#remove(String)} can deadlock if called directly.
   */
  protected final ConnectionFlowStep<I> StartTunneling =
      new ConnectionFlowStep<>(this, NEGOTIATING_CONNECT) {
        @Override
        boolean shouldSuppressInitialRequest() {
          return true;
        }

        protected ChannelFuture execute() {
          try {
            ChannelPipeline pipeline = ctx.pipeline();
            removeHandlerIfPresent(pipeline, "encoder");
            removeHandlerIfPresent(pipeline, "responseWrittenMonitor");
            removeHandlerIfPresent(pipeline, "decoder");
            removeHandlerIfPresent(pipeline, "requestReadMonitor");
            tunneling = true;
            return channel.newSucceededFuture();
          } catch (Throwable t) {
            return channel.newFailedFuture(t);
          }
        }
      };

  /**
   * Encrypts traffic on this connection with SSL/TLS.
   *
   * @param sslEngine the {@link SSLEngine} for doing the encryption
   * @param authenticateClients when {@code true}, client authentication is required; when {@code
   *     false}, the engine's client-auth configuration is left as-is (see {@link
   *     #encrypt(ChannelPipeline, SSLEngine, boolean)})
   * @return a Future for when the SSL handshake has completed
   */
  protected Future<Channel> encrypt(SSLEngine sslEngine, boolean authenticateClients) {
    return encrypt(ctx.pipeline(), sslEngine, authenticateClients);
  }

  /**
   * Encrypts traffic on this connection with SSL/TLS.
   *
   * @param pipeline the ChannelPipeline on which to enable encryption
   * @param sslEngine the {@link SSLEngine} for doing the encryption
   * @param authenticateClients when {@code true}, client authentication is required ({@link
   *     SSLEngine#setNeedClientAuth(boolean)}). When {@code false}, the client-authentication
   *     configuration of the supplied {@link SSLEngine} is left untouched, so callers can opt into
   *     requesting (but not requiring) a client certificate via their {@link
   *     org.littleshoot.proxy.SslEngineSource} (for example {@link
   *     SSLEngine#setWantClientAuth(boolean)} or Netty's {@code ClientAuth.OPTIONAL}).
   * @return a Future for when the SSL handshake has completed
   */
  protected Future<Channel> encrypt(
      ChannelPipeline pipeline, SSLEngine sslEngine, boolean authenticateClients) {
    LOG.debug("Enabling encryption with SSLEngine: {}", sslEngine);
    this.sslEngine = sslEngine;
    sslEngine.setUseClientMode(runsAsSslClient);
    if (authenticateClients) {
      sslEngine.setNeedClientAuth(true);
    }
    resumeReading();
    SslHandler handler = new SslHandler(sslEngine);
    if (pipeline.get("ssl") == null) {
      pipeline.addFirst("ssl", handler);
    } else {
      // The second SSL handler is added to handle the case
      // where the proxy (running as MITM) has to chain with
      // another SSL enabled proxy. The second SSL handler
      // is to perform SSL with the server.
      pipeline.addAfter("ssl", "sslWithServer", handler);
    }
    return handler.handshakeFuture();
  }

  /**
   * Encrypts the channel using the provided {@link SSLEngine}.
   *
   * @param sslEngine the {@link SSLEngine} for doing the encryption
   */
  protected ConnectionFlowStep<I> EncryptChannel(final SSLEngine sslEngine) {
    return new ConnectionFlowStep<>(this, HANDSHAKING) {
      @Override
      boolean shouldExecuteOnEventLoop() {
        return false;
      }

      @Override
      protected Future<?> execute() {
        return encrypt(sslEngine, !runsAsSslClient);
      }
    };
  }

  /**
   * Enables decompression and aggregation of content, which is useful for certain types of
   * filtering activity.
   */
  protected void aggregateContentForFiltering(ChannelPipeline pipeline, int numberOfBytesToBuffer) {
    pipeline.addLast("inflater", new HttpContentDecompressor(false, 0));
    pipeline.addLast("aggregator", new HttpObjectAggregator(numberOfBytesToBuffer));
  }

  /** Callback that's invoked if this connection becomes saturated. */
  protected void becameSaturated() {
    LOG.debug("Became saturated");
  }

  /** Callback that's invoked when this connection becomes writeable again. */
  protected void becameWritable() {
    LOG.debug("Became writeable");
  }

  /**
   * Override this to handle exceptions that occurred during asynchronous processing on the {@link
   * Channel}.
   */
  protected void exceptionCaught(Throwable cause) {}

  /**
   * Removes the handler with the given name if it is present in the pipeline.
   *
   * @param pipeline the pipeline from which to remove the handler.
   * @param handlerName the name of the handler to remove.
   */
  protected void removeHandlerIfPresent(ChannelPipeline pipeline, String handlerName) {
    if (pipeline.get(handlerName) != null) {
      pipeline.remove(handlerName);
    }
  }

  /*
   * *************************************************************************
   * State/Management
   **************************************************************************/
  /**
   * Disconnects. This will wait for pending writes to be flushed before disconnecting.
   *
   * @return {@code Future<Void>} for when we're done disconnecting. If we weren't connected, this
   *     returns null.
   */
  @Nullable Future<Void> disconnect() {
    if (channel == null) {
      return null;
    } else {
      final Promise<Void> promise = channel.newPromise();
      writeToChannel(Unpooled.EMPTY_BUFFER).addListener(future -> closeChannel(promise));
      return promise;
    }
  }

  private void closeChannel(final Promise<Void> promise) {
    channel
        .close()
        .addListener(
            future -> {
              if (future.isSuccess()) {
                promise.setSuccess(null);
              } else {
                promise.setFailure(future.cause());
              }
            });
  }

  /** Indicates whether this connection is saturated (i.e. not writeable). */
  protected boolean isSaturated() {
    return !channel.isWritable();
  }

  /** Utility for checking current state. */
  protected boolean is(ConnectionState state) {
    return currentState == state;
  }

  /**
   * If this connection is currently in the process of going through a {@link ConnectionFlow}, this
   * will return true.
   */
  protected boolean isConnecting() {
    return currentState.isPartOfConnectionFlow();
  }

  /** Updates the current state to the given value. */
  protected void become(ConnectionState state) {
    currentState = state;
  }

  protected ConnectionState getCurrentState() {
    return currentState;
  }

  public boolean isTunneling() {
    return tunneling;
  }

  @Nullable
  public SSLEngine getSslEngine() {
    return sslEngine;
  }

  /** Call this to stop reading. */
  protected void stopReading() {
    readingRequested = false;
    applyReadingRequested();
  }

  /**
   * Call this to resume reading.
   *
   * <p>Does not re-enable reading while reads are suspended by traffic shaping: that would bypass
   * the throttling, and the traffic shaping handler resumes reading itself once the throttling
   * delay has passed.
   */
  protected void resumeReading() {
    readingRequested = true;
    applyReadingRequested();
  }

  /**
   * Updates the channel's auto-read setting to match {@link #readingRequested}, on the channel's
   * event loop.
   *
   * <p>The traffic shaping handler runs on the channel's event loop and suspends reads in two steps
   * (disable auto-read, then mark reads as suspended). Updating auto-read from another thread could
   * slip in between and re-enable reading behind its back.
   *
   * <p>A call from another thread is queued, so it may run after a later call made on the event
   * loop. That's why the task applies the latest requested state instead of the one requested when
   * it was queued.
   *
   * <p>Does nothing if the channel isn't set yet, or if its event loop is shutting down.
   */
  private void applyReadingRequested() {
    Channel ch = channel;
    if (ch == null) {
      LOG.debug("Not changing reading: no channel yet");
      return;
    }
    EventLoop eventLoop = ch.eventLoop();
    if (eventLoop.inEventLoop()) {
      applyReadingRequested(ch);
    } else {
      try {
        eventLoop.execute(() -> applyReadingRequested(ch));
      } catch (RejectedExecutionException e) {
        LOG.debug("Not changing reading: event loop is shutting down", e);
      }
    }
  }

  private void applyReadingRequested(Channel ch) {
    if (!readingRequested) {
      LOG.debug("Stopped reading");
      ch.config().setAutoRead(false);
    } else if (isReadSuspendedByTrafficShaping(ch)) {
      LOG.debug("Not resuming reading: reads are suspended by traffic shaping");
    } else {
      LOG.debug("Resumed reading");
      ch.config().setAutoRead(true);
    }
  }

  /**
   * The attribute {@link AbstractTrafficShapingHandler} sets on a channel while it has suspended
   * reads to enforce the read limit. Netty keeps the key package-private, but {@link
   * AttributeKey#valueOf(String)} returns the same key instance for the same name.
   */
  static final AttributeKey<Boolean> TRAFFIC_SHAPING_READ_SUSPENDED =
      AttributeKey.valueOf(AbstractTrafficShapingHandler.class.getName() + ".READ_SUSPENDED");

  static boolean isReadSuspendedByTrafficShaping(Channel channel) {
    return channel.hasAttr(TRAFFIC_SHAPING_READ_SUSPENDED)
        && Boolean.TRUE.equals(channel.attr(TRAFFIC_SHAPING_READ_SUSPENDED).get());
  }

  /**
   * Request the ProxyServer for Filters.
   *
   * <p>By default, no-op filters are returned by DefaultHttpProxyServer. Subclasses of
   * ProxyConnection can change this behaviour.
   *
   * @param httpRequest Filter attached to the give HttpRequest (if any)
   */
  @Nullable
  protected HttpFilters getHttpFiltersFromProxyServer(HttpRequest httpRequest) {
    return proxyServer.getFiltersSource().filterRequest(httpRequest, ctx);
  }

  ProxyConnectionLogger getLOG() {
    return LOG;
  }

  /*
   * *************************************************************************
   * Adapting the Netty API
   **************************************************************************/
  @Override
  protected final void channelRead0(ChannelHandlerContext ctx, Object msg) {
    read(msg);
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
    this.ctx = ctx;
    channel = ctx.channel();
    super.handlerAdded(ctx);
  }

  @Override
  public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
    try {
      this.ctx = ctx;
      channel = ctx.channel();
      proxyServer.registerChannel(ctx.channel());
    } finally {
      super.channelRegistered(ctx);
    }
  }

  @Override
  public void channelUnregistered(ChannelHandlerContext ctx) throws Exception {
    proxyServer.unregisterChannel(ctx.channel());
    super.channelUnregistered(ctx);
  }

  /** Only once the Netty Channel is active to we recognize the ProxyConnection as connected. */
  @Override
  public final void channelActive(ChannelHandlerContext ctx) throws Exception {
    try {
      connected();
    } finally {
      super.channelActive(ctx);
    }
  }

  /** As soon as the Netty Channel is inactive, we recognize the ProxyConnection as disconnected. */
  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    try {
      disconnected();
    } finally {
      super.channelInactive(ctx);
    }
  }

  @Override
  public final void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
    LOG.debug("Writability changed. Is writable: {}", channel.isWritable());
    try {
      if (channel.isWritable()) {
        becameWritable();
      } else {
        becameSaturated();
      }
    } finally {
      super.channelWritabilityChanged(ctx);
    }
  }

  @Override
  public final void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    exceptionCaught(cause);
  }

  /**
   * We're looking for {@link IdleStateEvent}s to see if we need to disconnect.
   *
   * <p>Note - we don't care what kind of IdleState we got. Thanks to <a
   * href="https://github.com/qbast">bast</a> for pointing this out.
   */
  @Override
  public final void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    try {
      if (evt instanceof IdleStateEvent) {
        LOG.debug("Got idle");
        timedOut();
      }
    } finally {
      super.userEventTriggered(ctx, evt);
    }
  }

  /*
   * *************************************************************************
   * Activity Tracking/Statistics
   **************************************************************************/

  /** Utility handler for monitoring bytes read on this connection. */
  @Sharable
  protected abstract class BytesReadMonitor extends ChannelInboundHandlerAdapter {
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
      try {
        if (msg instanceof ByteBuf) {
          bytesRead(((ByteBuf) msg).readableBytes());
        }
      } catch (Throwable t) {
        LOG.warn("Unable to record bytesRead", t);
      } finally {
        super.channelRead(ctx, msg);
      }
    }

    protected abstract void bytesRead(int numberOfBytes);
  }

  /** Utility handler for monitoring requests read on this connection. */
  @Sharable
  protected abstract class RequestReadMonitor extends ChannelInboundHandlerAdapter {
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
      try {
        if (msg instanceof HttpRequest) {
          requestRead((HttpRequest) msg);
        }
      } catch (Throwable t) {
        LOG.warn("Unable to record bytesRead", t);
      } finally {
        super.channelRead(ctx, msg);
      }
    }

    protected abstract void requestRead(HttpRequest httpRequest);
  }

  /** Utility handler for monitoring responses read on this connection. */
  @Sharable
  protected abstract class ResponseReadMonitor extends ChannelInboundHandlerAdapter {
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
      try {
        if (msg instanceof HttpResponse) {
          responseRead((HttpResponse) msg);
        }
      } catch (Throwable t) {
        LOG.warn("Unable to record bytesRead", t);
      } finally {
        super.channelRead(ctx, msg);
      }
    }

    protected abstract void responseRead(HttpResponse httpResponse);
  }

  /** Utility handler for monitoring bytes written on this connection. */
  @Sharable
  protected abstract class BytesWrittenMonitor extends ChannelOutboundHandlerAdapter {
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
        throws Exception {
      try {
        if (msg instanceof ByteBuf) {
          bytesWritten(((ByteBuf) msg).readableBytes());
        }
      } catch (Throwable t) {
        LOG.warn("Unable to record bytesRead", t);
      } finally {
        super.write(ctx, msg, promise);
      }
    }

    protected abstract void bytesWritten(int numberOfBytes);
  }

  /** Utility handler for monitoring requests written on this connection. */
  @Sharable
  protected abstract static class RequestWrittenMonitor extends ChannelOutboundHandlerAdapter {
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
        throws Exception {
      HttpRequest originalRequest = null;
      if (msg instanceof HttpRequest) {
        originalRequest = (HttpRequest) msg;
      }

      if (null != originalRequest) {
        requestWriting(originalRequest);
      }

      super.write(ctx, msg, promise);

      if (null != originalRequest) {
        requestWritten(originalRequest);
      }

      if (msg instanceof HttpContent) {
        contentWritten((HttpContent) msg);
      }
    }

    /** Invoked immediately before an HttpRequest is written. */
    protected abstract void requestWriting(HttpRequest httpRequest);

    /** Invoked immediately after an HttpRequest has been sent. */
    protected abstract void requestWritten(HttpRequest httpRequest);

    /** Invoked immediately after an HttpContent has been sent. */
    protected abstract void contentWritten(HttpContent httpContent);
  }

  /** Utility handler for monitoring responses written on this connection. */
  @Sharable
  protected abstract class ResponseWrittenMonitor extends ChannelOutboundHandlerAdapter {
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
        throws Exception {
      try {
        if (msg instanceof HttpResponse) {
          responseWritten(((HttpResponse) msg));
        }
      } catch (Throwable t) {
        LOG.warn("Error while invoking responseWritten callback", t);
      } finally {
        super.write(ctx, msg, promise);
      }
    }

    protected abstract void responseWritten(HttpResponse httpResponse);
  }

  /**
   * Gets the channel handler context
   *
   * @return the channel handler context
   */
  public ChannelHandlerContext getContext() {
    return ctx;
  }
}
