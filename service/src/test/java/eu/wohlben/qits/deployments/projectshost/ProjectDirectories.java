package eu.wohlben.qits.deployments.projectshost;

import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.util.Optional;

/** {@link HttpProjectDirectory} outside CDI, at one address — for the pact and its test. */
public final class ProjectDirectories {

  public static final String BEARER = "test-deployments-machine-token";

  private ProjectDirectories() {}

  /** @param url qits-projects' base, {@code …/projects/api} */
  public static HttpProjectDirectory at(String url) {
    return at(url, null);
  }

  /** @param url the githost's base, {@code https://githost.qits.<domain>} */
  public static HttpProjectDirectory githostAt(String url) {
    return at(null, url);
  }

  /**
   * @param projectsUrl qits-projects' base, {@code …/projects/api}
   * @param gitHostUrl the githost's base, {@code https://githost.qits.<domain>}
   */
  public static HttpProjectDirectory at(String projectsUrl, String gitHostUrl) {
    HttpProjectDirectory directory = new HttpProjectDirectory();
    directory.url = projectsUrl;
    directory.gitHostUrl = gitHostUrl;
    directory.timeoutSeconds = 5;
    directory.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    directory.bearer = () -> Optional.of(BEARER);
    return directory;
  }

  /** {@link HttpHoldIssueDesk} the same way (qits-2803). */
  public static HttpHoldIssueDesk holdIssuesAt(String url) {
    HttpHoldIssueDesk desk = new HttpHoldIssueDesk();
    desk.url = url;
    desk.timeoutSeconds = 5;
    desk.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    desk.bearer = () -> Optional.of(BEARER);
    return desk;
  }
}
