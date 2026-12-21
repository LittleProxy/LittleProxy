package org.littleshoot.proxy.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCounted;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.ActivityTracker;
import org.littleshoot.proxy.HostResolver;
import org.littleshoot.proxy.HttpFilters;
import org.littleshoot.proxy.HttpFiltersAdapter;
import org.littleshoot.proxy.HttpFiltersSource;
import org.littleshoot.proxy.HttpFiltersSourceAdapter;

class ClientToProxyConnectionTest {

  private final DefaultHttpProxyServer proxyServer = mock();

  private ClientToProxyConnection createConnection(ActivityTracker... trackers) {
    when(proxyServer.getMaxInitialLineLength()).thenReturn(4096);
    when(proxyServer.getMaxHeaderSize()).thenReturn(8192);
    when(proxyServer.getMaxChunkSize()).thenReturn(8192);
    when(proxyServer.getIdleConnectionTimeout()).thenReturn(60);
    when(proxyServer.getFiltersSource()).thenReturn(mock(HttpFiltersSource.class));
    when(proxyServer.getActivityTrackers()).thenReturn(List.of(trackers));

    return new ClientToProxyConnection(proxyServer, null, false, mock(ChannelPipeline.class), null);
  }

  @Test
  void logTargetIsUpdatedOnEveryRequest() {
    ClientToProxyConnection connection = createConnection();
    // short-circuit every request, so none is forwarded to an upstream server
    when(proxyServer.getFiltersSource())
        .thenReturn(
            new HttpFiltersSourceAdapter() {
              @Override
              public HttpFilters filterRequest(HttpRequest request, ChannelHandlerContext ctx) {
                return new HttpFiltersAdapter(request, ctx) {
                  @Override
                  public HttpResponse clientToProxyRequest(HttpObject object) {
                    return new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN);
                  }
                };
              }
            });
    EmbeddedChannel channel = new EmbeddedChannel(connection);
    assertThat(connection.getLogTarget()).isNull();

    connection.readHTTPInitial(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "http://first.test/old"));
    assertThat(connection.getLogTarget()).isEqualTo("first.test");

    // reading a message (which logs it) already sees the new request's target
    connection.read(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "http://read.test/x"));
    assertThat(connection.getLogTarget()).isEqualTo("read.test");

    connection.readHTTPInitial(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "http://second.test:8080/x"));
    assertThat(connection.getLogTarget()).isEqualTo("second.test:8080");

    DefaultHttpRequest relative =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/origin-form");
    relative.headers().set(HttpHeaderNames.HOST, "third.test:8081");
    connection.readHTTPInitial(relative);
    assertThat(connection.getLogTarget()).isEqualTo("third.test:8081");
    channel.finishAndReleaseAll();
  }

  @Test
  @DisplayName("disconnected should notify all trackers even if one throws")
  void disconnectedShouldNotifyAllTrackersEvenIfOneThrows() {
    ActivityTracker throwingTracker = mock();
    doThrow(new RuntimeException("Test exception"))
        .when(throwingTracker)
        .clientDisconnected(any(), any());
    ActivityTracker normalTracker = mock();
    ClientToProxyConnection connection = createConnection(throwingTracker, normalTracker);

    connection.disconnected();

    verify(throwingTracker).clientDisconnected(connection.flowContext(), null);
    verify(normalTracker).clientDisconnected(connection.flowContext(), null);
  }

  @Test
  @DisplayName("disconnected should notify trackers when no exception occurs")
  void disconnectedShouldNotifyTrackersWhenNoException() {
    ActivityTracker normalTracker = mock();
    ClientToProxyConnection connection = createConnection(normalTracker);

    connection.disconnected();

    verify(normalTracker).clientDisconnected(connection.flowContext(), null);
  }

  @Test
  @DisplayName("client disconnect drains its queued writes on a pooled connection")
  void clientDisconnectDrainsQueuedWritesOnPooledConnection() throws Exception {
    ClientToProxyConnection client = createConnection();
    client.channel = new EmbeddedChannel();
    ProxyToServerConnection pooled = createPooledConnection(client);
    // Mid-CONNECT: the write is queued, and the connection is not in
    // serverConnectionsByHostAndPort because it is pooled.
    pooled.become(ConnectionState.NEGOTIATING_CONNECT);
    client.setCurrentServerConnection(pooled);

    DefaultHttpContent content = new DefaultHttpContent(Unpooled.buffer(4).writeInt(1));
    ChannelFuture deferred = pooled.write(content);
    assertThat(deferred.isDone()).isFalse();

    client.disconnected();

    assertThat(deferred.isDone())
        .as("the client's queued write must be failed when the client disconnects")
        .isTrue();
    assertThat(deferred.isSuccess()).isFalse();
    assertThat(content.refCnt()).as("the retained reference must be released").isEqualTo(1);
    content.release();
  }

  @Test
  @DisplayName("client A's disconnect keeps client B's queued writes on a shared pooled connection")
  void clientDisconnectKeepsOtherClientsQueuedWritesOnSharedPooledConnection() throws Exception {
    when(proxyServer.isPoolSharedMitmConnections()).thenReturn(true);
    ClientToProxyConnection clientA = createConnection();
    clientA.channel = new EmbeddedChannel();
    // A shared pooled MITM connection is tracked in the disconnecting client's map, exactly like a
    // CONNECT that created it there in readHTTPInitial.
    ProxyToServerConnection shared = createPooledConnection(clientA);
    shared.become(ConnectionState.NEGOTIATING_CONNECT);
    clientA.trackServerConnection("localhost:8080", shared);
    clientA.setCurrentServerConnection(shared);

    // Client B borrows the still-connecting connection; its write is deferred.
    ClientToProxyConnection clientB = createConnection();
    clientB.channel = new EmbeddedChannel();
    shared.setCurrentClientConnectionForRequest(clientB);
    DefaultHttpContent contentB = new DefaultHttpContent(Unpooled.buffer(4).writeInt(2));
    ChannelFuture futureB = shared.write(contentB);
    assertThat(futureB.isDone()).isFalse();

    clientA.disconnected();

    assertThat(futureB.isDone())
        .as("a pooled connection that survives the client must keep another client's queued writes")
        .isFalse();

    shared.failPendingWrites(null);
    contentB.release();
  }

  @Test
  @DisplayName("client disconnect closes a shared MITM connection whose response is on its way")
  void clientDisconnectClosesSharedMitmConnectionWithRequestInFlight() throws Exception {
    when(proxyServer.isPoolSharedMitmConnections()).thenReturn(true);
    ClientToProxyConnection client = createConnection();
    client.channel = new EmbeddedChannel();
    ProxyToServerConnection shared = createPooledConnection(client);
    EmbeddedChannel serverChannel = attachChannel(shared);
    client.trackServerConnection("localhost:8080", shared);
    shared.setCurrentClientConnectionForRequest(client);
    shared.write(get("/"));

    client.disconnected();
    serverChannel.runPendingTasks();

    assertThat(serverChannel.isOpen())
        .as("released, the connection would hand the response to the next client")
        .isFalse();
    serverChannel.finishAndReleaseAll();
  }

  @Test
  @DisplayName("a failed connection setup doesn't answer a request its client gave up on")
  void failedSetupDoesNotAnswerAbandonedRequest() throws Exception {
    ClientToProxyConnection client = createConnection();
    EmbeddedChannel clientChannel = new EmbeddedChannel();
    client.channel = clientChannel;
    ProxyToServerConnection serverConnection = mock();
    IOException cause = new IOException("closed by the request timeout");
    when(serverConnection.getInitialRequest()).thenReturn(get("/"));
    when(serverConnection.getServerHostAndPort()).thenReturn("localhost:8080");
    when(serverConnection.connectionFailed(cause)).thenReturn(false);
    when(serverConnection.initialRequestAbandonedBy(client)).thenReturn(true);

    client.serverConnectionFailed(serverConnection, ConnectionState.CONNECTING, cause);
    clientChannel.runPendingTasks();

    assertThat(clientChannel.outboundMessages())
        .as("the client got a 504 or was closed already; a 502 must not follow")
        .isEmpty();
    clientChannel.finishAndReleaseAll();
  }

  private static EmbeddedChannel attachChannel(ProxyToServerConnection connection)
      throws Exception {
    EmbeddedChannel serverChannel = new EmbeddedChannel();
    ChannelHandlerContext ctx = mock();
    when(ctx.channel()).thenReturn(serverChannel);
    connection.handlerAdded(ctx);
    connection.become(ConnectionState.AWAITING_INITIAL);
    return serverChannel;
  }

  @Test
  @DisplayName("flow completion resumes both the owning client and the borrowing client")
  void flowCompletionResumesOwningAndBorrowingClient() throws Exception {
    // Client A started the connection flow on its pooled connection.
    ClientToProxyConnection clientA = createConnection();
    clientA.channel = new EmbeddedChannel();
    ProxyToServerConnection connection = createPooledConnection(clientA);
    EmbeddedChannel serverChannel = new EmbeddedChannel();
    ChannelHandlerContext ctx = mock();
    when(ctx.channel()).thenReturn(serverChannel);
    connection.handlerAdded(ctx);
    connection.become(ConnectionState.NEGOTIATING_CONNECT);
    HttpRequest initialRequest =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
    connection.setInitialRequest(initialRequest);
    ConnectionFlow flow = new ConnectionFlow(clientA, connection, new Object());
    connection.setConnectionFlow(flow);
    // What ConnectionFlow.start() does for the client that started the flow.
    clientA.serverConnectionFlowStarted(connection);
    assertThat(clientA.channel.config().isAutoRead()).isFalse();

    // Client B borrows the connecting connection; its write is deferred, not sent.
    ClientToProxyConnection clientB = createConnection();
    clientB.channel = new EmbeddedChannel();
    connection.setCurrentClientConnectionForRequest(clientB);
    DefaultHttpContent contentB = new DefaultHttpContent(Unpooled.buffer(4).writeInt(1));
    ChannelFuture futureB = connection.write(contentB);
    assertThat(futureB.isDone()).isFalse();
    assertThat(clientB.channel.config().isAutoRead()).isFalse();

    // The flow completes successfully (ConnectionFlow.succeed()).
    flow.succeed();
    serverChannel.runPendingTasks();

    assertThat(futureB.isSuccess()).isTrue();
    assertThat(clientA.channel.config().isAutoRead())
        .as("the client that started the flow must resume reading")
        .isTrue();
    assertThat(clientB.channel.config().isAutoRead())
        .as("the client whose write was deferred must resume reading once it is written")
        .isTrue();

    Object outbound = serverChannel.readOutbound();
    assertThat(outbound).isSameAs(initialRequest);
    Object outboundChunk = serverChannel.readOutbound();
    ((ReferenceCounted) outboundChunk).release();
    contentB.release();
    serverChannel.finishAndReleaseAll();
  }

  private ProxyToServerConnection createPooledConnection(ClientToProxyConnection client)
      throws UnknownHostException {
    HostResolver hostResolver = mock();
    when(proxyServer.getServerResolver()).thenReturn(hostResolver);
    when(hostResolver.resolve(any(), anyInt()))
        .thenReturn(new InetSocketAddress("127.0.0.1", 8080));
    return ProxyToServerConnection.createForPool(
        proxyServer,
        mock(ServerConnectionPool.class),
        client,
        "localhost:8080",
        null,
        mock(HttpFilters.class),
        mock(HttpRequest.class),
        null);
  }

  @Test
  @DisplayName("encrypt requires a client certificate when authenticateClients is true")
  void encryptRequiresClientCertificateWhenAuthenticateClientsIsTrue() throws Exception {
    ClientToProxyConnection connection = createConnection();
    SSLEngine engine = newServerEngine();

    connection.encrypt(newRealPipeline(), engine, true);

    assertThat(engine.getNeedClientAuth()).isTrue();
  }

  @Test
  @DisplayName("encrypt leaves a plain engine unauthenticated when authenticateClients is false")
  void encryptLeavesPlainEngineUnauthenticatedWhenAuthenticateClientsIsFalse() throws Exception {
    ClientToProxyConnection connection = createConnection();
    SSLEngine engine = newServerEngine(); // default engine: neither need nor want

    connection.encrypt(newRealPipeline(), engine, false);

    assertThat(engine.getNeedClientAuth()).isFalse();
    assertThat(engine.getWantClientAuth()).isFalse();
  }

  @Test
  @DisplayName(
      "encrypt preserves setWantClientAuth from the SslEngineSource when authenticateClients is false")
  void encryptPreservesWantClientAuthWhenAuthenticateClientsIsFalse() throws Exception {
    ClientToProxyConnection connection = createConnection();
    SSLEngine engine = newServerEngine();
    engine.setWantClientAuth(true); // e.g. an engine built with Netty ClientAuth.OPTIONAL

    connection.encrypt(newRealPipeline(), engine, false);

    // Before the fix, encrypt() called setNeedClientAuth(false) here, which cleared this flag.
    assertThat(engine.getWantClientAuth()).isTrue();
    assertThat(engine.getNeedClientAuth()).isFalse();
  }

  @Test
  @DisplayName("a connection that isn't MITMing routes each request to its own host")
  void routesRequestToItsOwnHostWhenNotMitming() {
    ClientToProxyConnection connection = createConnection();

    assertThat(connection.isMitming()).isFalse();
    assertThat(connection.identifyHostAndPort(get("http://example.com:8080/")))
        .isEqualTo("example.com:8080");
  }

  @Test
  @DisplayName("a MITMing connection routes every request to the first CONNECT target")
  void routesRequestsToFirstConnectTargetWhenMitming() {
    ClientToProxyConnection connection = createConnection();

    connection.startMitming("example.com:443");
    connection.startMitming("other.example.com:443");

    assertThat(connection.isMitming()).isTrue();
    assertThat(connection.identifyHostAndPort(get("/"))).isEqualTo("example.com:443");
    assertThat(connection.identifyHostAndPort(get("http://other.example.com:8080/")))
        .isEqualTo("example.com:443");
  }

  private static HttpRequest get(String uri) {
    return new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
  }

  private static SSLEngine newServerEngine() throws Exception {
    return SSLContext.getDefault().createSSLEngine();
  }

  private static ChannelPipeline newRealPipeline() {
    return new EmbeddedChannel().pipeline();
  }
}
