package org.littleshoot.proxy;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.function.Supplier;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.littleshoot.proxy.impl.ProxyUtils;

/**
 * Interface for objects that filter {@link HttpObject}s, including both requests and responses, and
 * informs of different steps in request/response.
 *
 * <p>Multiple methods are defined, corresponding to different steps in the request processing
 * lifecycle. Some of these methods is given the current object (request, response or chunk) and is
 * allowed to modify it in place. Others provide a notification of when specific operations happen
 * (i.e. connection in queue, DNS resolution, SSL handshaking and so forth).
 *
 * <p>Because HTTP transfers can be chunked, for any given request or response, the filter methods
 * that can modify request/response in place may be called multiple times, once for the initial
 * {@link HttpRequest} or {@link HttpResponse}, and once for each subsequent {@link HttpContent}.
 * The last chunk will always be a {@link LastHttpContent} and can be checked for being last using
 * {@link ProxyUtils#isLastChunk(HttpObject)}.
 *
 * <p>{@link HttpFiltersSource#getMaximumRequestBufferSizeInBytes()} and {@link
 * HttpFiltersSource#getMaximumResponseBufferSizeInBytes()} can be used to instruct the proxy to
 * buffer the {@link HttpObject}s sent to all of its request/response filters, in which case it will
 * buffer up to the specified limit and then send either complete {@link HttpRequest}s or {@link
 * HttpResponse}s to the filter methods. When buffering, if the proxy receives more data than fits
 * in the specified maximum bytes to buffer, the proxy will stop processing the request and respond
 * with a 502 Bad Gateway error.
 *
 * <p>A new instance of {@link HttpFilters} is created for each request, so these objects can be
 * stateful.
 *
 * <p>To monitor (and time measure?) the different steps the request/response goes through, many
 * informative methods are provided. Those steps are reported in the following order:
 *
 * <ol>
 *   <li>clientToProxyRequest
 *   <li>proxyToServerConnectionQueued
 *   <li>proxyToServerResolutionStarted
 *   <li>proxyToServerResolutionSucceeded
 *   <li>proxyToServerRequest (can be multiple if chunked)
 *   <li>proxyToServerConnectionStarted
 *   <li>proxyToServerConnectionFailed (if connection couldn't be established)
 *   <li>proxyToServerConnectionSSLHandshakeStarted (only if HTTPS required)
 *   <li>proxyToServerConnectionSucceeded
 *   <li>proxyToServerRequestSending
 *   <li>proxyToServerRequestSent
 *   <li>serverToProxyResponseReceiving
 *   <li>serverToProxyResponse (can be multiple if chunked)
 *   <li>serverToProxyResponseReceived
 *   <li>proxyToClientResponse
 * </ol>
 */
public interface HttpFilters {
  /**
   * Filters requests on their way from the client to the proxy. To interrupt processing of this
   * request and return a response to the client immediately, return an HttpResponse here.
   * Otherwise, return null to continue processing as usual.
   *
   * <p><b>Important:</b> When returning a response, you must include a mechanism to allow the
   * client to determine the length of the message (see <a
   * href="https://tools.ietf.org/html/rfc7230#section-3.3.3">RFC 7230, section 3.3.3</a> ).
   *
   * <p>For messages that may contain a body, you may do this by setting the Transfer-Encoding to
   * chunked, setting an appropriate Content-Length, or by adding a "Connection: close" header to
   * the response (which will instruct LittleProxy to close the connection). If the short-circuit
   * response contains body content, it is recommended that you return a FullHttpResponse.
   *
   * @param httpObject Client to Proxy HttpRequest (and HttpContent, if chunked)
   * @return a short-circuit response, or null to continue processing as usual
   */
  @Nullable HttpResponse clientToProxyRequest(@NonNull HttpObject httpObject);

  /**
   * Filters requests on their way from the proxy to the server. To interrupt processing of this
   * request and return a response to the client immediately, return an HttpResponse here.
   * Otherwise, return null to continue processing as usual.
   *
   * <p><b>Important:</b> When returning a response, you must include a mechanism to allow the
   * client to determine the length of the message (see <a
   * href="https://tools.ietf.org/html/rfc7230#section-3.3.3">RFC 7230, section 3.3.3</a> ). For
   * messages that may contain a body, you may do this by setting the Transfer-Encoding to chunked,
   * setting an appropriate Content-Length, or by adding a "Connection: close" header to the
   * response. (which will instruct LittleProxy to close the connection). If the short-circuit
   * response contains body content, it is recommended that you return a FullHttpResponse.
   *
   * @param httpObject Proxy to Server HttpRequest (and HttpContent, if chunked)
   * @return a short-circuit response, or null to continue processing as usual
   */
  @Nullable HttpResponse proxyToServerRequest(@NonNull HttpObject httpObject);

  /** Informs filter that proxy to server request is being sent. */
  void proxyToServerRequestSending();

  /** Informs filter that the HTTP request, including any content, has been sent. */
  void proxyToServerRequestSent();

  /**
   * Filters responses on their way from the server to the proxy.
   *
   * @param httpObject Server to Proxy HttpResponse (and HttpContent, if chunked)
   * @return the modified (or unmodified) HttpObject. Returning null will force a disconnect.
   */
  @Nullable HttpObject serverToProxyResponse(@NonNull HttpObject httpObject);

  /**
   * Informs filter that a timeout occurred before the server response was received by the client.
   * The timeout may have occurred while the client was sending the request, waiting for a response,
   * or after the client started receiving a response (i.e. if the response from the server
   * "stalls").
   *
   * <p>See {@link HttpProxyServerBootstrap#withIdleConnectionTimeout(int)} for information on
   * setting the timeout.
   */
  void serverToProxyResponseTimedOut();

  /** Informs filter that server to proxy response is being received. */
  void serverToProxyResponseReceiving();

  /** Informs filter that server to proxy response has been received. */
  void serverToProxyResponseReceived();

  /**
   * Filters responses on their way from the proxy to the client.
   *
   * @param httpObject Proxy to Client HttpResponse (and HttpContent, if chunked)
   * @return the modified (or unmodified) HttpObject. Returning null will force a disconnect.
   */
  @Nullable HttpObject proxyToClientResponse(@NonNull HttpObject httpObject);

  /** Informs filter that proxy to server connection is in queue. */
  void proxyToServerConnectionQueued();

  /**
   * Filter DNS resolution from proxy to server.
   *
   * @param resolvingServerHostAndPort Server "HOST:PORT"
   * @return alternative address resolution. Returning null will let normal DNS resolution continue.
   */
  @Nullable InetSocketAddress proxyToServerResolutionStarted(
      @NonNull String resolvingServerHostAndPort);

  /**
   * Informs filter that proxy to server DNS resolution failed for the specified host and port.
   *
   * @param hostAndPort hostname and port the proxy failed to resolve
   */
  void proxyToServerResolutionFailed(@NonNull String hostAndPort);

  /**
   * Informs filter that proxy to server DNS resolution has happened.
   *
   * @param serverHostAndPort Server "HOST:PORT"
   * @param resolvedRemoteAddress Address it was proxyToServerResolutionSucceeded to
   */
  void proxyToServerResolutionSucceeded(
      @NonNull String serverHostAndPort, @NonNull InetSocketAddress resolvedRemoteAddress);

  /** Informs filter that proxy to server connection is initiating. */
  void proxyToServerConnectionStarted();

  /** Informs filter that proxy to server ssl handshake is initiating. */
  void proxyToServerConnectionSSLHandshakeStarted();

  /**
   * Informs filter that proxy to server connection has failed. Reported for any step of
   * establishing the connection, including an HTTP {@code CONNECT} handshake with a chained proxy,
   * and when a filter aborts that handshake by returning null from {@code serverToProxyResponse}.
   */
  void proxyToServerConnectionFailed();

  /**
   * Informs filter that proxy to server connection has succeeded. Also reported for {@code CONNECT}
   * requests, once the connection flow completes: the tunnel (or {@code CONNECT} handshake with a
   * chained proxy) is established, or the client-side MITM handshake finishes. It is not reported
   * when an already established pooled connection is reused without any new connection flow.
   *
   * @param serverCtx the {@link io.netty.channel.ChannelHandlerContext} used to connect to the
   *     server
   */
  void proxyToServerConnectionSucceeded(@NonNull ChannelHandlerContext serverCtx);

  /**
   * Allow this proxy to act as an SSL man in the middle.
   *
   * <p>Has no impact if man in the middle is not enabled.
   *
   * @return true to allow mitm, false to not mitm the proxy to server connection.
   */
  boolean proxyToServerAllowMitm();

  /**
   * Notifies the filter that a WebSocket frame has been received and is about to be forwarded.
   * Called after the HTTP connection has been upgraded to WebSocket.
   *
   * <p>The {@code frameBytes} contain the raw, unmodified WebSocket frame as received from the
   * network. Client-to-server frames are masked per RFC 6455; server-to-client frames are not.
   *
   * <p>This method is informational — the frame cannot be modified or suppressed here.
   *
   * <p><b>Important:</b> The {@code frameBytes} supplier must be called synchronously within this
   * method. Storing the supplier for later invocation will result in undefined behavior as the
   * underlying buffer is released after this method returns.
   *
   * @param frameBytes the raw bytes of the WebSocket frame
   * @param fromClient true if the frame was sent by the client, false if sent by the server
   */
  default void webSocketFrameReceived(Supplier<byte[]> frameBytes, boolean fromClient) {}

  /**
   * The maximum time the proxy may spend on this request, or null for no limit (the default).
   *
   * <p>The time counts from the moment the proxy reads the request line and headers until the whole
   * response has been passed on to the client: it includes sending the request body, connecting to
   * the server, waiting for the response and passing on the response body. Unlike {@link
   * HttpProxyServerBootstrap#withIdleConnectionTimeout(Duration)}, it is not reset by activity, so
   * a server that keeps sending data slowly cannot hold the request open beyond it.
   *
   * <p>If the request is buffered (see {@link HttpFiltersSource#shouldBufferRequest(HttpRequest)}),
   * the filters only exist once its whole body has been received, so the limit cannot interrupt the
   * upload itself. The time the upload took still counts: if the time is already up, the request
   * times out right away, before {@link #clientToProxyRequest(HttpObject)} sees it, and it is not
   * forwarded to the server.
   *
   * <p>When the time is up:
   *
   * <ul>
   *   <li>if no part of the response has reached the client yet, {@link
   *       #serverToProxyResponseTimedOut()} is called and the client gets a 504 Gateway Timeout
   *       (passed through {@link #proxyToClientResponse(HttpObject)}) with {@code Connection:
   *       close}, then the client connection is closed;
   *   <li>otherwise (the response is already on its way, or the client has pipelined another
   *       request since, so a 504 would answer the wrong one), the client connection is closed at
   *       once, without waiting for pending output to reach a client that may have stopped reading.
   * </ul>
   *
   * <p>Closing the client connection also closes the server connections it uses, so a late response
   * from the server can never be taken for the response to a later request.
   *
   * <p>For a {@code CONNECT} request the time covers establishing the tunnel, until the client gets
   * {@code 200 Connection established}; it does not limit the tunnel itself. Requests sent through
   * a MITM'd tunnel get their own filters, and so their own limit. For a WebSocket upgrade, the
   * time ends when the {@code 101 Switching Protocols} response reaches the client.
   *
   * <p>Called once per request, right after the {@link HttpFilters} instance is created by {@link
   * HttpFiltersSource#filterRequest(HttpRequest, ChannelHandlerContext)}.
   *
   * @return the maximum duration of this request; null, zero or negative means no limit
   */
  default @Nullable Duration requestTimeout() {
    return null;
  }
}
