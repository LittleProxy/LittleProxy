package org.littleshoot.proxy.extras;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.handler.codec.http.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.littleshoot.proxy.FlowContext;
import org.littleshoot.proxy.FullFlowContext;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class ActivityLoggerTest {

  @Mock private FlowContext flowContext;
  @Mock private FullFlowContext fullFlowContext;
  @Mock private HttpRequest request;
  @Mock private HttpResponse response;
  @Mock private HttpHeaders requestHeaders;
  @Mock private HttpHeaders responseHeaders;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(request.headers()).thenReturn(requestHeaders);
    when(response.headers()).thenReturn(responseHeaders);
  }

  @Test
  void testClfFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.CLF);
    setupMocks();

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("CLF Log: " + tracker.lastLogMessage);
    // Expecting: 127.0.0.1 - - [Date] "GET /test HTTP/1.1" 200 100
    assertTrue(tracker.lastLogMessage.contains("127.0.0.1 - - ["));
    assertTrue(tracker.lastLogMessage.contains("] \"GET /test HTTP/1.1\" 200 100"));
  }

  @Test
  void testJsonFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.JSON);
    setupMocks();

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("JSON Log: " + tracker.lastLogMessage);
    assertTrue(tracker.lastLogMessage.startsWith("{"));
    assertTrue(tracker.lastLogMessage.contains("\"client_ip\":\"127.0.0.1\""));
    assertTrue(tracker.lastLogMessage.contains("\"method\":\"GET\""));
    assertTrue(tracker.lastLogMessage.contains("\"uri\":\"/test\""));
    assertTrue(tracker.lastLogMessage.contains("\"status\":200"));
    assertTrue(tracker.lastLogMessage.contains("\"bytes\":100"));
  }

  @Test
  void testElfFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.ELF);
    setupMocks();
    when(requestHeaders.get("Referer")).thenReturn("http://referrer.com");
    when(requestHeaders.get("User-Agent")).thenReturn("Mozilla/5.0");

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("ELF Log: " + tracker.lastLogMessage);
    // host ident authuser [date] "request" status bytes "referer" "user-agent"
    // 127.0.0.1 - - [Date] "GET /test HTTP/1.1" 200 100 "http://referrer.com"
    // "Mozilla/5.0"
    assertTrue(tracker.lastLogMessage.startsWith("127.0.0.1 - - ["));
    assertTrue(
        tracker.lastLogMessage.contains(
            "] \"GET /test HTTP/1.1\" 200 100 \"http://referrer.com\" \"Mozilla/5.0\""));
  }

  @Test
  void testW3cFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.W3C);
    setupMocks();
    when(requestHeaders.get("User-Agent")).thenReturn("Mozilla/5.0");

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("W3C Log: " + tracker.lastLogMessage);
    // date time c-ip cs-method cs-uri-stem sc-status sc-bytes cs(User-Agent)
    // YYYY-MM-DD HH:MM:SS 127.0.0.1 GET /test 200 100 "Mozilla/5.0"
    assertTrue(tracker.lastLogMessage.contains(" 127.0.0.1 GET /test 200 100 \"Mozilla/5.0\""));
  }

  @Test
  void testLtsvFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.LTSV);
    setupMocksWithDelay();

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    // Simulate delay
    try {
      Thread.sleep(10);
    } catch (InterruptedException ignored) {
    }
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("LTSV Log: " + tracker.lastLogMessage);
    // time:... host:127.0.0.1 method:GET uri:/test status:200 size:100 duration:>=0
    // ua:Mozilla/5.0
    assertTrue(
        tracker.lastLogMessage.contains(
            "host:127.0.0.1\tmethod:GET\turi:/test\tstatus:200\tsize:100\tduration:"));
  }

  @Test
  void testCsvFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.CSV);
    setupMocksWithDelay();

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("CSV Log: " + tracker.lastLogMessage);
    // "timestamp","127.0.0.1","GET","/test",200,100,duration,"Mozilla/5.0"
    assertTrue(tracker.lastLogMessage.contains("\",\"127.0.0.1\",\"GET\",\"/test\",200,100,"));
    assertTrue(tracker.lastLogMessage.endsWith(",\"Mozilla/5.0\""));
  }

  @Test
  void testHaproxyFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.HAPROXY);
    setupMocksWithDelay();

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("HAProxy Log: " + tracker.lastLogMessage);
    // 127.0.0.1 [date] "GET /test HTTP/1.1" 200 100 duration
    assertTrue(tracker.lastLogMessage.startsWith("127.0.0.1 ["));
    assertTrue(tracker.lastLogMessage.contains("] \"GET /test HTTP/1.1\" 200 100 "));
  }

  @Test
  void testSquidFormat() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.SQUID);
    setupMocks();

    tracker.requestReceivedFromClient(flowContext, request, "test-request-id");
    tracker.responseSentToClient(flowContext, response, "test-request-id");

    System.out.println("Squid Log: " + tracker.lastLogMessage);
    // time elapsed remotehost code/status bytes method URL rfc931
    // peerstatus/peerhost type
    // Check that elapsed time is present (we can't check exact value easily but
    // check structure)
    // 1234567890.123 0 127.0.0.1 ...
    // We now expect something >= 0, not necessarily hardcoded 0.
    // Regex: timestamp space duration space ip ...
    assertTrue(
        tracker.lastLogMessage.matches(
            ".*\\d+ \\d+ 127\\.0\\.0\\.1 TCP_MISS/200 100 GET /test - DIRECT/- -.*"));
  }

  @Test
  void interimResponseDoesNotCompleteRequest() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.CLF);
    setupMocks();
    HttpResponse continueResponse =
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE);

    tracker.requestReceivedFromClient(flowContext, request, "request-1");
    tracker.responseSentToClient(flowContext, continueResponse, "request-1");
    assertThat(tracker.lastLogMessage).isNull();

    tracker.responseSentToClient(flowContext, response, "request-1");
    assertThat(tracker.lastLogMessage).contains("\"GET /test HTTP/1.1\" 200 100");
  }

  @Test
  void disconnectDropsOnlyPendingRequestsOfThatFlow() {
    TestableActivityLogger tracker = new TestableActivityLogger(LogFormat.CLF);
    setupMocks();
    FlowContext otherFlowContext = mock();

    tracker.requestReceivedFromClient(flowContext, request, "request-1");
    tracker.requestReceivedFromClient(otherFlowContext, request, "request-2");
    tracker.clientDisconnected(otherFlowContext, null);

    tracker.responseSentToClient(otherFlowContext, response, "request-2");
    assertThat(tracker.lastLogMessage).isNull();

    tracker.responseSentToClient(flowContext, response, "request-1");
    assertThat(tracker.lastLogMessage).contains("\"GET /test HTTP/1.1\" 200 100");
  }

  private static class TestableActivityLogger extends ActivityLogger {
    String lastLogMessage;

    public TestableActivityLogger(LogFormat logFormat) {
      super(logFormat);
    }

    @Override
    protected void log(String message) {
      this.lastLogMessage = message;
    }
  }

  private void setupMocks() {
    setupMocksCommon();
  }

  private void setupMocksWithDelay() {
    setupMocksCommon();
    when(requestHeaders.get("User-Agent")).thenReturn("Mozilla/5.0");
  }

  private void setupMocksCommon() {
    InetSocketAddress clientAddr = mock(InetSocketAddress.class);
    InetAddress inetAddr = mock(InetAddress.class);
    when(flowContext.getClientAddress()).thenReturn(clientAddr);
    when(clientAddr.getAddress()).thenReturn(inetAddr);
    when(inetAddr.getHostAddress()).thenReturn("127.0.0.1");

    when(request.method()).thenReturn(HttpMethod.GET);
    when(request.uri()).thenReturn("/test");
    when(request.protocolVersion()).thenReturn(HttpVersion.HTTP_1_1);

    when(response.status()).thenReturn(HttpResponseStatus.OK);
    when(responseHeaders.get("Content-Length")).thenReturn("100");
  }
}
