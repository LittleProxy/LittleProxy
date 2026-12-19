package org.littleshoot.proxy;

import io.netty.handler.codec.http.HttpRequest;

/**
 * Interface for objects that can authenticate someone for using our Proxy on the basis of a
 * username and password.
 */
public interface ProxyAuthenticator {
  /**
   * Authenticates the user using the specified userName and password.
   *
   * @param userName The username.
   * @param password The password.
   * @return <code>true</code> if the credentials are acceptable, otherwise <code>false</code>.
   */
  boolean authenticate(String userName, String password);

  /**
   * Authenticates the user using the specified credentials, with access to the request being
   * authenticated (e.g. to take the target host or headers into account). Override this method to
   * make request-aware decisions; the default implementation ignores the request and delegates to
   * {@link #authenticate(String, String)}.
   *
   * <p><b>Note:</b> authentication happens once per client connection: after the first successful
   * call, later requests on the same (keep-alive or MITM-tunnelled) connection are not
   * authenticated again, even for a different target host or different headers. Use {@link
   * HttpFilters} for authorization that must be enforced on every request.
   *
   * @param userName The username.
   * @param password The password.
   * @param request The request carrying the credentials.
   * @return <code>true</code> if the credentials are acceptable, otherwise <code>false</code>.
   */
  default boolean authenticate(String userName, String password, HttpRequest request) {
    return authenticate(userName, password);
  }

  /**
   * The realm value to be used in the request for proxy authentication ("Proxy-Authenticate"
   * header). Returning null will cause the string "Restricted Files" to be used by default.
   */
  String getRealm();
}
