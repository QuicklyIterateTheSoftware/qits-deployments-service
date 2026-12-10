package eu.wohlben.qits.deployments.pacts;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * <b>A loopback port that stays held, in front of a pact mock server that binds port 0</b>
 * (qits-3681). A {@code QuarkusTestProfile} must name its mock idp's URL before the application
 * starts, but the pact mock server only binds once a test runs it. Choosing a free port up front and
 * binding the mock on it later left a window in which any other listener in the run could take the
 * port ({@code Bind Address already in use}). The relay closes it: it binds port 0 when the profile
 * first asks and never lets go, the application is configured with that port, and each test's mock
 * server binds a port of its own the kernel picks, which the relay forwards to while the test runs.
 *
 * <p>Once per JVM per {@code name}, whichever classloader asks: the profile is instantiated in two
 * classloaders and a static field is not shared between them, so the listening port and the current
 * target are kept in system properties, and only JDK types cross between the loaders.
 */
final class PactMockRelay {

  private PactMockRelay() {}

  /** The relay's listening port for {@code name}, bound on first use and held for the JVM's life. */
  static int port(String name) {
    synchronized (System.class) {
      String parked = System.getProperty(name + ".relay-port");
      if (parked != null) {
        return Integer.parseInt(parked);
      }
      try {
        ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread accept = new Thread(() -> accept(name, listener), name + "-relay");
        accept.setDaemon(true);
        accept.start();
        System.setProperty(name + ".relay-port", String.valueOf(listener.getLocalPort()));
        return listener.getLocalPort();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /** Points the relay for {@code name} at the mock server now listening on {@code mockPort}. */
  static void target(String name, int mockPort) {
    System.setProperty(name + ".relay-target", String.valueOf(mockPort));
  }

  private static void accept(String name, ServerSocket listener) {
    while (true) {
      Socket downstream;
      try {
        downstream = listener.accept();
      } catch (IOException e) {
        return;
      }
      String target = System.getProperty(name + ".relay-target");
      try {
        if (target == null) {
          downstream.close();
          continue;
        }
        Socket upstream = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(target));
        pump(name, downstream, upstream);
        pump(name, upstream, downstream);
      } catch (IOException e) {
        close(downstream);
      }
    }
  }

  /** Copies {@code from} into {@code to} until either end goes, then closes both. */
  private static void pump(String name, Socket from, Socket to) {
    Thread copy =
        new Thread(
            () -> {
              try (InputStream in = from.getInputStream();
                  OutputStream out = to.getOutputStream()) {
                in.transferTo(out);
              } catch (IOException e) {
                // either end went away; closing both below is all there is to do
              } finally {
                close(from);
                close(to);
              }
            },
            name + "-relay-pump");
    copy.setDaemon(true);
    copy.start();
  }

  private static void close(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      // already gone
    }
  }
}
