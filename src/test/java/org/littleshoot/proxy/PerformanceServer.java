package org.littleshoot.proxy;

import java.util.List;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.DefaultHandler;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.eclipse.jetty.util.resource.ResourceFactory;

/** This launches a Jetty-based HTTP server that serves static files from the perfsite folder. */
public class PerformanceServer {
  public void run(int port) throws Exception {
    Server server = new Server();
    ServerConnector connector = new ServerConnector(server);
    connector.setPort(port);
    server.addConnector(connector);

    ResourceHandler resource_handler = new ResourceHandler();
    resource_handler.setDirAllowed(true);
    resource_handler.setWelcomeFiles(List.of("index.html"));
    resource_handler.setBaseResource(
        ResourceFactory.of(resource_handler).newResource("./performance/site/"));

    server.setHandler(new Handler.Sequence(resource_handler, new DefaultHandler()));

    server.start();
    System.out.println("Started performance file server at port: " + port);
    server.join();
  }

  public static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 9000;
    new PerformanceServer().run(port);
  }
}
