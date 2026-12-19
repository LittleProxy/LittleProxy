package org.littleshoot.proxy.impl;

import static org.mockito.Mockito.*;

import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit test for issue #439: ClientToProxyConnection.timedOut() must close an idle client even when
 * its server connection has never read any data (lastReadTime == 0).
 *
 * <p>The original code only closed the client when {@code lastReadTime <=
 * currentServerConnection.lastReadTime}, which is never true while the server's lastReadTime is 0.
 * The client is now also closed when it is between requests: no request is awaiting a response, and
 * neither side is in the middle of a message body (see also #53).
 *
 * @see <a href="https://github.com/LittleProxy/LittleProxy/issues/439">Issue #439</a>
 */
public class ClientToProxyTimeoutBugTest {

  private ChannelHandlerContext ctx;
  private Channel channel;
  private ChannelPipeline pipeline;
  private ChannelConfig channelConfig;
  private EventLoop eventLoop;
  private DefaultHttpProxyServer proxyServer;

  private ClientToProxyConnection clientToProxyConnection;

  /** Sets up the test by creating a ClientToProxyConnection with mocked dependencies. */
  @BeforeEach
  public void setUp() throws Exception {
    // Create mocks manually
    ctx = mock(ChannelHandlerContext.class);
    channel = mock(Channel.class);
    pipeline = mock(ChannelPipeline.class);
    channelConfig = mock(ChannelConfig.class);
    eventLoop = mock(EventLoop.class);
    proxyServer = mock(DefaultHttpProxyServer.class);

    // Mock channel and its components
    when(channel.pipeline()).thenReturn(pipeline);
    when(channel.config()).thenReturn(channelConfig);
    when(ctx.channel()).thenReturn(channel);
    when(ctx.pipeline()).thenReturn(pipeline);
    when(channel.eventLoop()).thenReturn(eventLoop);

    // Mock proxyServer to return valid configuration values for pipeline initialization
    when(proxyServer.getMaxInitialLineLength()).thenReturn(4096);
    when(proxyServer.getMaxHeaderSize()).thenReturn(8192);
    when(proxyServer.getMaxChunkSize()).thenReturn(8192);
    when(proxyServer.getIdleConnectionTimeout()).thenReturn(60);
    when(proxyServer.isAcceptProxyProtocol()).thenReturn(false);
    when(proxyServer.isTransparent()).thenReturn(false);
    when(proxyServer.getProxyAlias()).thenReturn("test-proxy");
    when(proxyServer.getFiltersSource())
        .thenReturn(mock(org.littleshoot.proxy.HttpFiltersSource.class));

    // Create ClientToProxyConnection - constructor is package-private
    clientToProxyConnection =
        new ClientToProxyConnection(
            proxyServer,
            null, // no SSL
            false, // don't authenticate clients
            pipeline,
            null // no traffic shaping handler
            );

    // Inject the mocked context using reflection
    Field ctxField = ProxyConnection.class.getDeclaredField("ctx");
    ctxField.setAccessible(true);
    ctxField.set(clientToProxyConnection, ctx);

    // Inject the mocked channel using reflection
    Field channelField = ProxyConnection.class.getDeclaredField("channel");
    channelField.setAccessible(true);
    channelField.set(clientToProxyConnection, channel);
  }

  /**
   * The client has read data, the server connection has never read any (lastReadTime == 0) and no
   * request is pending: the idle client must be closed.
   */
  @Test
  public void testTimedOut_WhenServerNeverRead_ShouldCallSuperTimedOut() throws Exception {
    // Set up the scenario that triggers the bug:
    // 1. Client has read data (lastReadTime > 0)
    // 2. Server connection exists but has never read (lastReadTime == 0)

    // Set client.lastReadTime > 0 using reflection
    long clientLastReadTime = System.currentTimeMillis();
    Field lastReadTimeField = ProxyConnection.class.getDeclaredField("lastReadTime");
    lastReadTimeField.setAccessible(true);
    lastReadTimeField.set(clientToProxyConnection, clientLastReadTime);

    // Create a mock ProxyToServerConnection with lastReadTime = 0
    ProxyToServerConnection mockServerConnection = mock(ProxyToServerConnection.class);

    // Use reflection to set lastReadTime = 0 on the mock server connection
    Field serverLastReadTimeField = ProxyConnection.class.getDeclaredField("lastReadTime");
    serverLastReadTimeField.setAccessible(true);
    serverLastReadTimeField.set(mockServerConnection, 0L);

    // Set currentServerConnection using reflection
    Field currentServerConnectionField =
        ClientToProxyConnection.class.getDeclaredField("currentServerConnection");
    currentServerConnectionField.setAccessible(true);
    currentServerConnectionField.set(clientToProxyConnection, mockServerConnection);

    // Use Mockito spy to verify that super.timedOut() (which calls disconnect()) is called
    ClientToProxyConnection spyConnection = spy(clientToProxyConnection);

    // Stub disconnect to avoid actual channel operations
    doReturn(null).when(spyConnection).disconnect();

    // Call timedOut() on the spy
    Method timedOutMethod = ClientToProxyConnection.class.getDeclaredMethod("timedOut");
    timedOutMethod.setAccessible(true);
    timedOutMethod.invoke(spyConnection);

    verify(spyConnection, times(1)).disconnect();
  }

  /**
   * Additional test to verify the behavior when currentServerConnection is null. This should always
   * call super.timedOut() - this works correctly even with the bug.
   *
   * <p>When currentServerConnection is null, the first part of the OR condition is true:
   * "currentServerConnection == null" evaluates to TRUE So disconnect() is called regardless of the
   * fix.
   */
  @Test
  public void testTimedOut_WhenNoServerConnection_ShouldCallSuperTimedOut() throws Exception {
    // Ensure currentServerConnection is null
    Field currentServerConnectionField =
        ClientToProxyConnection.class.getDeclaredField("currentServerConnection");
    currentServerConnectionField.setAccessible(true);
    currentServerConnectionField.set(clientToProxyConnection, null);

    // Set client.lastReadTime > 0
    long clientLastReadTime = System.currentTimeMillis();
    Field lastReadTimeField = ProxyConnection.class.getDeclaredField("lastReadTime");
    lastReadTimeField.setAccessible(true);
    lastReadTimeField.set(clientToProxyConnection, clientLastReadTime);

    // Use Mockito spy to verify disconnect() is called
    ClientToProxyConnection spyConnection = spy(clientToProxyConnection);
    doReturn(null).when(spyConnection).disconnect();

    // Call timedOut() using reflection
    Method timedOutMethod = ClientToProxyConnection.class.getDeclaredMethod("timedOut");
    timedOutMethod.setAccessible(true);
    timedOutMethod.invoke(spyConnection);

    // When currentServerConnection is null, the first part of the OR condition is true
    // so disconnect() should be called - this works correctly even with the bug
    verify(spyConnection, times(1)).disconnect();
  }

  /**
   * Test to verify the behavior when server.lastReadTime > client.lastReadTime.
   *
   * <p>In this case, the server has been more active (sent data more recently). The condition
   * "lastReadTime <= currentServerConnection.lastReadTime" evaluates to TRUE (e.g., 1000 <= 2000),
   * so disconnect() SHOULD be called.
   *
   * <p>This is correct behavior and works both with and without the fix.
   */
  @Test
  public void testTimedOut_WhenServerMoreActive_ShouldCallSuperTimedOut() throws Exception {
    // Set client.lastReadTime = 1000 (less recent)
    Field lastReadTimeField = ProxyConnection.class.getDeclaredField("lastReadTime");
    lastReadTimeField.setAccessible(true);
    lastReadTimeField.set(clientToProxyConnection, 1000L);

    // Create mock server connection with lastReadTime = 2000 (more recent)
    ProxyToServerConnection mockServerConnection = mock(ProxyToServerConnection.class);
    Field serverLastReadTimeField = ProxyConnection.class.getDeclaredField("lastReadTime");
    serverLastReadTimeField.setAccessible(true);
    serverLastReadTimeField.set(mockServerConnection, 2000L);

    // Set currentServerConnection
    Field currentServerConnectionField =
        ClientToProxyConnection.class.getDeclaredField("currentServerConnection");
    currentServerConnectionField.setAccessible(true);
    currentServerConnectionField.set(clientToProxyConnection, mockServerConnection);

    // Use Mockito spy to verify disconnect() is called
    ClientToProxyConnection spyConnection = spy(clientToProxyConnection);
    doReturn(null).when(spyConnection).disconnect();

    // Call timedOut() using reflection
    Method timedOutMethod = ClientToProxyConnection.class.getDeclaredMethod("timedOut");
    timedOutMethod.setAccessible(true);
    timedOutMethod.invoke(spyConnection);

    // When server.lastReadTime > client.lastReadTime, the condition
    // lastReadTime <= serverLastReadTime evaluates to true (1000 <= 2000)
    // so disconnect() SHOULD be called - this is correct behavior
    verify(spyConnection, times(1)).disconnect();
  }
}
