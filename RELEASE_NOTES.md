# Release Notes

- 2.13.1 (30.12.2026, https://github.com/LittleProxy/LittleProxy/milestone/58?closed=1)
  - Keep the query of absolute URIs that have no path (#894) by Vu Tien Trinh
  - Accept IPv6 addresses in the address option (#896) by Vu Tien Trinh
  - Respect address and port from the config file in Launcher (#897)
  - Fix false 502 for the request that follows a 504 Gateway Timeout (#898)

- 2.13.0 (21.12.2026, https://github.com/LittleProxy/LittleProxy/milestone/57?closed=1)
  - report `HttpFilters#proxyToServerConnectionSucceeded()` and `proxyToServerConnectionFailed()` for `CONNECT` requests too (direct tunnels and `CONNECT` through a chained proxy), always to the filters of the request that started the connection. Behaviour change: filters on `CONNECT` requests now receive these callbacks, which they never did before, and a filter that aborts the `CONNECT` handshake by returning `null` from `serverToProxyResponse()` is now reported as a failure. An exception thrown by these callbacks during `CONNECT` negotiation is logged and ignored instead of closing the connection (#814) (#890)
  - add connection `id`, `side` (`client`/`upstream`) and the target `host[:port]` to core connection log messages; credentials, paths and queries are never logged (#814) (#890)
  - add `ProxyAuthenticator#authenticate(String, String, HttpRequest)` (default method, delegates to the two-argument one) so that authenticators can decide based on the request, e.g. target host or headers; a rejection results in `407` (#888)
  - report the cause to `ChainedProxy#connectionFailed()` when a chained proxy rejects `CONNECT` (non-2xx status) or a SOCKS4/SOCKS5 handshake fails (rejected connect, unacceptable auth method, failed password auth, unexpected reply); it used to be `null`. Malformed `CONNECT` responses from a chained proxy are rejected (#888)
  - #819 respond 502 and resume reading from the client when the upstream server drops the connection before responding (typically during large request uploads), instead of leaving the client, and the next request on its keep-alive connection, hanging
  - fix MITM through a chained proxy hanging when the `CONNECT` request is ref-counted (#887)
  - release the initial request at most once, also when a connection retry cannot be set up (#811) (#889)
  - fix WebSocket frames sent right after the `101 Switching Protocols` handshake (by the client or by the origin server) being rejected or lost (#892)
  - update Netty to 4.2.22.Final (#882) and Jackson to 2.23.1 (#886)

- 2.12.0 (08.12.2026, https://github.com/LittleProxy/LittleProxy/milestone/56?closed=1)
  - #55 add per-request timeout -- see `HttpFilters#requestTimeout()` (#876) (#877)
  - #51 allow buffering only selected requests -- see `HttpFiltersSource#shouldBufferRequest()` (#873)
  - #67 report client MITM handshake failures -- see `ActivityTracker#clientMitmHandshakeFailed()` (#879)
  - correlate proxy activity with ULID request IDs -- see `requestId` parameter in `ActivityTracker` (#824) by Charles Lescot
  - #35 fix WebSocket upgrade in non-transparent mode (#872)
  - #25 tell MITM clients when the server closes the connection (#870)
  - #53 close idle client connection after an unanswered request (#874)
  - #875 keep the client open while a proxied response is on its way (#880)
  - fix race when generating the key store in `SelfSignedSslEngineSource` (#877)

- 2.11.0 (28.11.2026, https://github.com/LittleProxy/LittleProxy/milestone/55?closed=1)
  - #827 don't block the Netty event loop while an upstream connection is being established; buffer writes until the connection is ready (#832)
  - #854 respond 502 (or close the client connection, if the response was already under way) when the upstream server closes the connection before the response is complete, instead of leaving the client waiting forever (#855)
  - #856 fix MITM requests being sent upstream over plain HTTP to port 80 instead of the CONNECT target's TLS connection (regression in 2.10.0) (#865)
  - #866 fix per-request MITM pool creating new upstream connections without TLS (#867)
  - keep a MITM client connected when a new upstream connection is closed while connecting, so the connection flow can fall back to the next chained proxy or answer 502 (#867)
  - #858 fix keep-alive requests losing their body or getting a 502 when sent right after the previous response (regression in 2.10.0) (#861)
  - #859 fix race on pooled connections where the next response could be decoded without its request; fix 3+ pipelined requests on a pooled connection being answered to the wrong client/filters (#862)
  - fix 1xx interim responses (e.g. `100 Continue`, `103 Early Hints`) being treated as the final response, which lost the final response's body (#862)
  - #863 fix pipelined requests on non-pooled connections: responses are now decoded and filtered with their own request and filters (e.g. `GET` followed by `HEAD` no longer results in a 502) (#864)
  - fix read throttling (`withThrottling`) being silently bypassed by backpressure resuming reads (#852) (#853)

- 2.10.0 (23.11.2026, https://github.com/LittleProxy/LittleProxy/milestone/54?closed=1)
  - #83 add optional shared server connection pool, pluggable via Java ServiceLoader (disabled by default; see `docs/pooling-features.md`) (#724) (#799) (#802) (#807) (#826) by Charles Lescot
  - #6 fail connection flow on idle timeout while connecting to upstream (e.g. chained proxy never answering CONNECT): client socket no longer stays in CLOSE_WAIT by Andrei Solntsev (#849)
  - #152 fix ByteBuf leak of the copied request (with request aggregation enabled) for CONNECT tunnels and client disconnects by Andrei Solntsev (#847)
  - fix `ActivityLogger` leaking outstanding requests when a flow ends without a response (timeout or exception) by Charles Lescot
  - Remove dead MITM TLS-detection code from ProxyToServerConnection by Charles Lescot (#825)
  - #98 document running LittleProxy on Android by Andrei Solntsev (#848)
  - Bump Netty from 4.2.17.Final to 4.2.21.Final (#838) (#846)
  - Bump Selenium from 4.48.0 to 4.53.0 (#820) (#835) (#850)

- 2.9.1 (28.08.2026, https://github.com/LittleProxy/LittleProxy/milestone/53?closed=1)
  - Bump Netty from 4.2.16.Final to 4.2.17.Final (#782)
  - Bump Selenium from 4.46.0 to 4.48.0 (#784) (#792)
  - Bump Guava from 33.6.0-jre to 33.7.1-jre (#787) (#788)

- 2.9.0 (06.08.2026, https://github.com/LittleProxy/LittleProxy/milestone/52?closed=1)
  - #737 Fix order of handlers to support proxy protocol decoding for inbound requests (#729) by Krasimir Marinov
  - fix "IllegalReferenceCountException: null" on ClientToProxyConnection (#625) by James Baldassari
  - #71 Fix assumption about CONNECT in MITM mode should use SSL (#717) by Charles Lescot
  - #77 Fix: CONNECT response not returned to HttpFilters (#721) by Charles Lescot
  - #57 Fix: Upstream Socks Proxy Not Authenticating (#719) by Charles Lescot
  - Bump netty.version from 4.2.15.Final to 4.2.16.Final (#770)
  - Bump org.seleniumhq.selenium:selenium-java from 4.45.0 to 4.46.0 (#771)

- 2.8.0 (27.06.2026, https://github.com/LittleProxy/LittleProxy/milestone/51?closed=1)
  - Fix unsupported `com.lmax.disruptor` scope (#744) by Alexey Venderov
  - Bump selenium from 4.41.0 to 4.45.0
  - Bump jackson from 2.21.2 to 2.22.0
  - Bump netty from 4.2.12.Final to 4.2.15.Final (#761)
  - Bump dnsjava from 3.6.4 to 3.6.5 (#754)

- 2.7.0 (06.04.2026, https://github.com/LittleProxy/LittleProxy/milestone/50?closed=1)
  - fix WebSocket proxying by Andrei Solntsev
  - add WebSocket frame observation hook by Andrei Solntsev
  - #464 fix authentication bug when forwarding request with "Proxy-Authorization" header to a chained proxy (#691) by Charles Lescot
  - quickly resolve localhost name (#698) by Andrei Solntsev
  - #56 #439 fix timeout detection logic in ClientToProxyConnection (#699) by Charles Lescot
  - #680 fix issue with generated jks and cert at root (#681) by Charles Lescot
  - migration to log4j2 and async logging available (#684) by Charles Lescot
  - enhance ActivityTracker interface with new lifecycle methods (#708) by Charles Lescot
  - add unit test demonstrating how to do "internal redirect" (#68) (#718) by Charles Lescot

- 2.6.0 (19.01.2026, https://github.com/LittleProxy/LittleProxy/milestone/49?closed=1)
  - Feature/activity tracker logging (#668) by Charles Lescot
  - add explicit logging support with "activity_log_format" option (CLI and config file) supporting CLF, ELF, JSON, LTSV, CSV, SQUID, HAPROXY formats (#668) by Charles Lescot
  - move littleproxy.properties and log4j.xml in standard maven location (#667) by Charles Lescot
  - fix: LittleProxy is not starting with jdk higher than jdk 11. (#669) by Charles Lescot
  - migrate LittleProxy own tests from MockServer to WireMock (#670) by Charles Lescot
  - bump Selenium from 4.39.0 to 4.40.0 (#676)

- 2.5.0 (19.12.2025, https://github.com/LittleProxy/LittleProxy/milestone/48?closed=1)
  - enhance documentation with run.bash script options (#659) by Charles Lescot
  - add the --server option to Launch proxy as a server (#660) by Charles Lescot
  - Add the --log-config option to launcher (#661) by Charles Lescot
  - Add the --config option to launcher (#662) by Charles Lescot
  - add options "--name", "--address", "--nic", "--allow_local_only", "--authenticate_ssl_clients", "--transparent", "--throttling", "--allow_requests_to_origin_server" (#666) by Charles Lescot
  - add options "--proxy_alias", "--allow_proxy_protocol option", "--send_proxy_protocol", "--client_to_proxy_worker_threads", "--proxy_to_server_worker_threads" options (#666) by Charles Lescot
  - remove unused and deprecated NetworkUtils.java (#663) by Charles Lescot
  - remove "withListenOnAllAddresses" method from DefaultHttpProxyServer.java and HttpProxyServerBootstrap.java (#664) by Charles Lescot

- 2.4.7 (15.12.2025, https://github.com/LittleProxy/LittleProxy/milestone/47?closed=1)
  - Bump Netty from 4.2.7.Final to 4.2.9.Final (#655) (#658)
  - bump Selenium from 4.38.0 to 4.39.0 (#653)

- 2.4.6 (28.10.2025, https://github.com/LittleProxy/LittleProxy/milestone/46?closed=1)
  - Bump Netty from 4.2.5.Final to 4.2.7.Final
  - Bump Log4j from 2.25.1 to 2.25.2
  - Bump Selenium from 4.35.0 to 4.38.0
  - remove most Guava usages

- 2.4.5 (08.09.2025, https://github.com/LittleProxy/LittleProxy/milestone/45?closed=1)
  - fix compile warnings (#610) by leeyazhou
  - bump Selenium from 4.34.0 to 4.35.0 (#604)
  - bump Netty from 4.2.3.Final to 4.2.5.Final (#611) (#605)
  - bump Jackson from 2.19.2 to 2.20.0 (#609)

- 2.4.4 (10.08.2025, https://github.com/LittleProxy/LittleProxy/milestone/44?closed=1)
  - Bump Netty from 4.2.2.Final to 4.2.3.Final (#596)
  - Bump Jackson from 2.19.1 to 2.19.2 (#598)
  - Bump Log4j from 2.25.0 to 2.25.1 (#595)

- 2.4.3 (02.07.2025, https://github.com/LittleProxy/LittleProxy/milestone/43?closed=1)
  - added "autoStop" property for ServerGroup (#590)  --  thanks to Alex Panchenko
  - fix problem when proxy is stopped quickly after starting (#590)  --  thanks to Alex Panchenko
  - Bump selenium from 4.32.0 to 4.34.0 (#588)
  - Bump netty from 4.2.1.Final to 4.2.2.Final (#582)
  - Bump jackson from 2.19.0 to 2.19.1 (#584)
  - Bump log4j from 2.24.3 to 2.25.0 (#585)

- 2.4.2 (08.05.2025, https://github.com/LittleProxy/LittleProxy/milestone/42?closed=1)
  - fix memory leak in ProxyToServerConnection (#573)
  - Bump selenium from 4.31.0 to 4.32.0 (#576)
  - Bump netty from 4.2.0.Final to 4.2.1.Final (#577)

- 2.4.1 (22.04.2025, https://github.com/LittleProxy/LittleProxy/milestone/41?closed=1)
  - Bump netty from 4.1.116.Final to 4.2.0.Final (#550) (#564)
  - Bump selenium from 4.27.0 to 4.31.0 (#546) (#560) (#566)
  - Bump dnsjava from 3.6.2 to 3.6.3
  - Bump slf4j from 2.0.16 to 2.0.17 (#549)
  - Bump jackson from 2.18.2 to 2.18.3 (#554)

- 2.4.0 (02.01.2025, https://github.com/LittleProxy/LittleProxy/milestone/40?closed=1)
  - Migrate nullability annotations from JSR 305 to JSpecify (#533) (#534)
  - Bump Netty from 4.1.115.Final to 4.1.116.Final (#530)
  - Bump Log4j from 2.24.2 to 2.24.3 (#527)
  - Bump Guava from 33.3.1-jre to 33.4.0-jre (#528)

- 2.3.3 (04.12.2024, https://github.com/LittleProxy/LittleProxy/milestone/39?closed=1)
  - Bump Netty from 4.1.114.Final to 4.1.115.Final (#521)
  - Bump Selenium from 4.26.0 to 4.27.0 (#524)
  - Bump Jackson from 2.18.1 to 2.18.2 (#525)

- 2.3.2 (06.11.2024, https://github.com/LittleProxy/LittleProxy/milestone/38?closed=1)
  - Expose proxy to server ctx to access client address  --  thanks to Teodora Kostova (#520)
  - Bump Netty from 4.1.113.Final to 4.1.114.Final
  - Bump Selenium from 4.25.0 to 4.26.0

- 2.3.1 (30.09.2024, https://github.com/LittleProxy/LittleProxy/milestone/37?closed=1)
  - Bump org.seleniumhq.selenium:selenium-java from 4.24.0 to 4.25.0 (#492)
  - Bump dnsjava:dnsjava from 3.6.1 to 3.6.2 (#491)
  - Bump org.apache.logging.log4j:log4j-core from 2.23.1 to 2.24.1 (#489) (#497)

- 2.3.0 (06.09.2024, https://github.com/LittleProxy/LittleProxy/milestone/36?closed=1)
  - #487 remove UDP protocol support (#488)
  - Bump Netty from 4.1.112.Final to 4.1.113.Final (#486)

- 2.2.4 (04.09.2024, https://github.com/LittleProxy/LittleProxy/milestone/35?closed=1)
  - Bump Selenium from 4.22.0 to 4.24.0
  - Bump Netty from 4.1.111.Final to 4.1.112.Final
  - Bump dnsjava from 3.5.3 to 3.6.1

- 2.2.3 (21.06.2024, https://github.com/LittleProxy/LittleProxy/milestone/34?closed=1)
  - Bump selenium from 4.21.0 to 4.22.0 (#433)
  - #37 fix ClassCastException: "PooledUnsafeDirectByteBuf cannot be cast to HttpObject" (#434)

- 2.2.2 (12.06.2024, https://github.com/LittleProxy/LittleProxy/milestone/33?closed=1)
  - Bump selenium from 4.20.0 to 4.21.0
  - Bump jackson from 2.17.0 to 2.17.1
  - Bump netty from 4.1.109.Final to 4.1.111.Final

- 2.2.1 (25.04.2024, https://github.com/LittleProxy/LittleProxy/milestone/32?closed=1)
  - Bump Netty from 4.1.107.Final to 4.1.109.Final
  - Bump Selenium from 4.18.1 to 4.20.0
  - Bump Jackson from 2.16.1 to 2.17.0
  - Bump Slf4j from 2.0.12 to 2.0.13
  - Bump Log4j from 2.23.0 to 2.23.1
  - Bump Guava from 33.0.0-jre to 33.1.0-jre

- 2.2.0 (22.02.2024, https://github.com/LittleProxy/LittleProxy/milestone/31?closed=1)
  - Move the project from groupId "xyz.rogfam" to "io.github.littleproxy"
  - Migrate from JUnit4/Hamcrest to JUnit5/AssertJ (#373)
  - Bump Netty from 4.1.106.Final to 4.1.107.Final (#376)
  - Bump Selenium from 4.17.0 to 4.18.1 (#378) (#379)
  - Bump log4j from 2.22.1 to 2.23.0 (#381)

- 2.1.2 (07.02.2024, https://github.com/LittleProxy/LittleProxy/milestone/30?closed=1)
  - Refactoring & code cleanup & setup IDEA inspections (#370) (#371)
  - Bump Netty from 4.1.103.Final to 4.1.106.Final
  - Bump slf4j from 2.0.9 to 2.0.12
  - Bump log4j from 2.22.0 to 2.22.1 (#357)
  - Bump Selenium from 4.16.1 to 4.17.0 (#367)
  - Bump Guava from 32.1.3-jre to 33.0.0-jre

- 2.1.1 (15.12.2023, https://github.com/LittleProxy/LittleProxy/milestone/29?closed=1)
  - Bump Netty from 4.1.101.Final to 4.1.103.Final   #345 #346
  - Bump selenium from 4.15.0 to 4.16.1   #343 #344
  - Bump log4j from 2.21.1 to 2.22.0  #336
  - Bump commons-lang3 from 3.13.0 to 3.14.0   #338

- 2.1.0 (20.11.2023, https://github.com/LittleProxy/LittleProxy/milestone/28?closed=1)
  - Upgrade from Java 8 to Java 11+
  - Bump Selenium from 4.13.0 to 4.15.0
  - Bump Netty from 4.1.99.Final to 4.1.101.Final
  - Bump Jackson from 2.15.2 to 2.16.0
  - Bump Log4j from 2.20.0 to 2.21.1
  - Bump Guava from 32.1.2-jre to 32.1.3-jre
 
- 2.0.22 (08.10.2023, https://github.com/LittleProxy/LittleProxy/milestone/27?closed=1)
  - #35 Fix Websocket race condition while protocol switching  --  thanks to Craig Andrews for PR #308
  - #307 bump Netty from 4.1.98.Final to 4.1.99.Final

- 2.0.21 (27.09.2023, https://github.com/LittleProxy/LittleProxy/milestone/26?closed=1)
  - #301 Always use a new connection for websockets  --  thanks to Craig Andrews
  - #299 fix problem with filtering proxy Authorization header  --  thanks to Matthias Kraaz for PR #304
  - #297 #306 Bump org.seleniumhq.selenium:selenium-java from 4.12.0 to 4.13.0
  - #303 Bump `netty.version` from 4.1.97.Final to 4.1.98.Final.

- 2.0.20 (04.09.2023, https://github.com/LittleProxy/LittleProxy/milestone/25?closed=1)
  - #295 #131 fix memory leak "LEAK: ByteBuf.release() was not called..."  --  thanks to Sujit Joshi for the fix
  - #284 #291 Bump netty.version from 4.1.95.Final to 4.1.97.Final
  - #286 #293 Bump org.seleniumhq.selenium:selenium-java from 4.10.0 to 4.12.0
  - #285 Bump org.apache.commons:commons-lang3 from 3.12.0 to 3.13.0
  - #287 Bump com.google.guava:guava from 32.1.1-jre to 32.1.2-jre
  - #294 Bump slf4j.version from 2.0.7 to 2.0.9 

- 2.0.19 (22.07.2023, https://github.com/LittleProxy/LittleProxy/milestone/24?closed=1)
  - #283 fix memory leak: On proxy connection unregister, unregister downstream channels - thanks to Craig Andrews
  - #274 Bump Selenium from 4.9.1 to 4.10.0 (see https://github.com/SeleniumHQ/selenium)
  - #266 Bump Jackson from 2.15.1 to 2.15.2
  - #281 Bump guava from 32.0.0-jre to 32.1.1-jre
  - #282 Bump Netty from 4.1.93.Final to 4.1.95.Final
  - #264 Migrate Jetty 9 to Jetty 11 - thanks to Valery Yatsynovich

- 2.0.18 (29.05.2023, https://github.com/LittleProxy/LittleProxy/milestone/23?closed=1)
  - Bump Selenium from 4.8.3 to 4.9.1 (see https://github.com/SeleniumHQ/selenium)
  - #242 Bump Netty from 4.1.90.Final to 4.1.93.Final
  - Bump Jackson from 2.14.2 to 2.15.1
  - Bump guava from 31.1-jre to 32.0.0-jre

- 2.0.17 (01.04.2023, https://github.com/LittleProxy/LittleProxy/milestone/22?closed=1)
  - #235 Bump netty.version from 4.1.89.Final to 4.1.90.Final
  - bump Jackson from 2.13.4 to latest 2.14.2 (fixes several CVEs)
  - #236 Bump slf4j.version from 2.0.6 to 2.0.7
  - #241 Bump selenium-java from 4.8.1 to 4.8.3

- 2.0.16 (27.02.2023, https://github.com/LittleProxy/LittleProxy/milestone/21?closed=1)
  - rename "master" branch to "main"
  - #207 Remove redundant file generated by unit test  --  thanks to Valery Yatsynovich
  - #206 Export certificate to generated by SelfSignedMitmManager KeyStore directory  --  thanks to Valery Yatsynovich
  - Bump slf4j.version from 2.0.5 to 2.0.6
  - Bump log4j-core from 2.19.0 to 2.20.0
  - Bump selenium-java from 4.7.1 to 4.8.1
  - Bump netty.version from 4.1.86.Final to 4.1.89.Final

- 2.0.15 (14.12.2022, https://github.com/LittleProxy/LittleProxy/milestone/20?closed=1)
  - Bump netty-codec-haproxy from 4.1.85.Final to 4.1.86.Final
  - Bump selenium-java from 4.6.0 to 4.7.1
  - Bump slf4j.version from 2.0.4 to 2.0.5
  - Bump httpclient from 4.5.13 to 4.5.14

- 2.0.14 (21.11.2022, https://github.com/LittleProxy/LittleProxy/milestone/19?closed=1)
  - #184 Respectful KeyStore file path while generating certs by `SelfSignedMitmManager`  --  thanks to Valery Yatsynovich
  - #187 CI: run build on all major OS-s  --  thanks to Valery Yatsynovich
  - #183 Bump netty from 4.1.82.Final to 4.1.85.Final  --  thanks to Valery Yatsynovich for fixing tests after upgrading Netty.
  - #189 Bump slf4j.version from 2.0.3 to 2.0.4
  - Bump jackson-databind from 2.13.2.2 to 2.13.4
  - #191 Bump dnsjava from 3.5.1 to 3.5.2

- 2.0.13 (04.10.2022)
  - #170 restore transitive dependencies in generated pom  --  thanks to Mateusz Pietryga for PR #171
  - Bump slf4j from 2.0.1 to 2.0.3
  - Bump selenium-java from 4.4.0 to 4.5.0

- 2.0.12 (23.09.2022)
  - #145 Restore Keep-Alive value when filtering short-circuit response  --  thanks to krlvm for PR
  - Bump netty from 4.1.79.Final to 4.1.82.Final
  - Bump slf4j from 1.7.36 to 2.0.1
  - Bump log4j-core from 2.18.0 to 2.19.0

- 2.0.11 (13.08.2022)
  - #131 fix memory leak: release byte buffer when closing request - see PR #141
  - #142 fix some "modify response" problem, see https://github.com/adamfisk/LittleProxy/issues/359
  - #144 HTTP CONNECT can't be Keep-Alive - thanks Michel Belleau for PR #144

- 2.0.10 (20.07.2022)
  - #135 Bump netty.version from 4.1.77.Final to 4.1.79.Final
  - #132 Bump selenium-java from 4.1.4 to 4.3.0
  - #118 Bump dnsjava from 3.5.0 to 3.5.1

- 2.0.9 (10.05.2022)
  - #115 reverted to maven-shade-plugin 3.2.4 (because 3.3.0 generated artifact without compile/runtime dependencies)

- 2.0.8 (06.05.2022)
  - #26 fixed TLS 1.3 handshake bug  --  thanks Dan Powell for PR https://github.com/LittleProxy/LittleProxy/pull/26
  - Bumped log4j-core from 2.17.0 to 2.17.2
  - Bumped netty from 4.1.71 to 4.1.76
  - Bumped slf4j from 1.7.30 to 1.7.36
  - Bumped jackson from 2.11.3 to 2.12.6.1
  - Bumped guava from 30.1-jre to 31.1-jre
  - Bumped commons-cli from 1.4 to 1.5.0
  - Relocated slf4j-log4j to slf4j-reload4j
  - moved the project to https://github.com/LittleProxy/LittleProxy
  - moved CI from Travis to https://github.com/LittleProxy/LittleProxy/actions

- 2.0.7 (21.12.2021)
  - Bumped log4j-core from 2.16.0 to 2.17.0

- 2.0.6
  - Use single Hamcrest dependency in tests
  - Improve logging performance
  - Bumped netty-codec from 4.1.63.Final to 4.1.68.Final
  - Bump netty-codec-http from 4.1.68.Final to 4.1.71.Final
  - Bumped log4j-core from 2.14.0 to 2.16.0
  - Added public key file

- 2.0.5
  - Bumped jetty-server from 9.4.34.v20201102 to 9.4.41.v20210516.

- 2.0.4
  - Android compatibility fix (PR #76)
  - Fix NoSuchElementException when switching protocols to WebSocket (PR #78)
  - Prevent NullPointerException in ProxyUtils::isHEAD (PR #79)
  - Fixes in ThrottlingTest, Upgrade to Netty 4.1.63.Final (PR #65)
  - Fix NPEs in getReadThrottle and getWriteThrottle when globalTrafficShapingHandler is null (PR #80)

- 2.0.3
  - Upgrade guava to 30.1
  - Threads are now set as daemon (not user, which is the default) threads so the JVM exits as expected when all other threads stop.
  - Close thread pool if proxy fails to start

- 2.0.2
  - Support for WebSockets with MITM in transparent mode
  - Support for per request conditional MITM

- 2.0.1
  - Removed beta tag from version
  - Updated various dependency versions
  - Re-ordered the release notes so the newest stuff is at the top

- 2.0.0-beta-6
  - Cleaned up old code to conform with newer version of Netty
  - Deprecated UDT support because it's deprecated in Netty
  - Removed performance test code because it seems to be confusing GitHub into thinking that this is a PHP project

- 2.0.0-beta-5
  - Treat an upstream SOCKS proxy as if it is the origin server
  - Fixed memoryLeak in ClientToProxyConnection

- 2.0.0-beta-4
  - Allow users to set their own server group within the bootstrap helper
  - Added support for chained SOCKS proxies

- 2.0.0-beta-3
  - Upgraded Netty, guava, Hamcrest, Jetty, Selenium, Apache commons cli and lang3
  - Upgrade Maven plugins to the latest versions

- 2.0.0-beta-2
  - Added support for proxy protocol.  See https://www.haproxy.com/blog/haproxy/proxy-protocol/ and https://www.haproxy.org/download/1.8/doc/proxy-protocol.txt for protocol details.

- 2.0.0-beta-1
  - New Maven coordinates
  - Moved from Java 7 to 8
  - Updated dependency versions
  - **Breaking change:**  Made client details available to ChainedProxyManager
  - Refactored MITM manager to accept engine with user-defined parameters
  - Added ability to load keystore from classpath
