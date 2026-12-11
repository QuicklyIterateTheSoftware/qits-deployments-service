package eu.wohlben.qits.deployments.projectshost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.deployments.deployments.control.HoldIssueDesk;
import eu.wohlben.qits.deployments.deployments.control.ProjectDirectoryException;
import eu.wohlben.qits.deployments.githost.GitHostBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * qits-projects' release request read and issue doors (qits-2803), over the JDK {@link HttpClient},
 * with this component's own {@code qits} client bearer ({@link GitHostBearer}, {@code qits:system},
 * which all three doors admit). The pact rows are {@code Contracts.PROJECTS}.
 *
 * <pre>
 * GET  &lt;url&gt;/repositories/{repoId}/release-requests/{qualifiedId} → request.deployHoldBy,
 *                                                                  request.deployHoldReason,
 *                                                                  request.items[].workItem.qualifiedId
 * POST &lt;url&gt;/work                         {archetype: ISSUE, …}  → qualifiedId
 * POST &lt;url&gt;/work/{qualifiedId}/status    {target: RESOLVED, reason}
 * </pre>
 *
 * <p>Dialled at {@code qits.deployments.projects.url}, as {@link HttpProjectDirectory} is. Read and
 * written as JSON trees, so no wire type joins the native image's reflection list.
 */
@ApplicationScoped
public class HttpHoldIssueDesk implements HoldIssueDesk {

  private static final Logger LOG = Logger.getLogger(HttpHoldIssueDesk.class);

  static final int DETAIL_MAX_CHARS = 300;

  private static final ObjectMapper JSON = new ObjectMapper();

  @ConfigProperty(name = "qits.deployments.projects.url")
  String url;

  @ConfigProperty(name = "qits.deployments.release.url")
  Optional<String> releaseUrl = Optional.empty();

  @ConfigProperty(name = "qits.deployments.projects.timeout-seconds")
  long timeoutSeconds;

  @Inject QitsHttpClients clients;

  @Inject GitHostBearer bearer;

  private volatile HttpClient client;

  private HttpClient client() {
    HttpClient existing = client;
    if (existing == null) {
      synchronized (this) {
        existing = client;
        if (existing == null) {
          existing =
              clients.wrap(
                  HttpClient.newBuilder()
                      .version(HttpClient.Version.HTTP_1_1)
                      .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                      .build());
          client = existing;
        }
      }
    }
    return existing;
  }

  @Override
  public Optional<Held> releaseRequest(String repoId, String releaseRequestQualifiedId) {
    String path =
        "/repositories/"
            + segment(repoId)
            + "/release-requests/"
            + segment(releaseRequestQualifiedId);
    HttpResponse<String> response = send(releaseBase(), "GET", path, null);
    if (response.statusCode() == 404) {
      return Optional.empty();
    }
    JsonNode request = answer("GET", path, response, 200).path("request");
    String workItem = null;
    for (JsonNode item : request.path("items")) {
      workItem = text(item.path("workItem"), "qualifiedId");
      if (workItem != null) {
        break;
      }
    }
    // deployHoldReason is qits-2806's: a qits-projects older than it sends none, which reads as no
    // reason given.
    return Optional.of(
        new Held(text(request, "deployHoldBy"), workItem, text(request, "deployHoldReason")));
  }

  @Override
  public String open(String projectId, String title, String description, String relatedTo) {
    ObjectNode body = JSON.createObjectNode();
    body.put("archetype", "ISSUE");
    body.put("project", projectId);
    body.put("title", title);
    body.put("description", description);
    if (relatedTo != null) {
      body.put("relatedTo", relatedTo);
    }
    JsonNode created = answer("POST", "/work", send("POST", "/work", body), 201);
    String qualifiedId = text(created, "qualifiedId");
    if (qualifiedId == null) {
      throw new ProjectDirectoryException("qits-projects answered POST /work without `qualifiedId`");
    }
    return qualifiedId;
  }

  @Override
  public void resolve(String issueQualifiedId, String reason) {
    String path = "/work/" + segment(issueQualifiedId) + "/status";
    ObjectNode body = JSON.createObjectNode();
    body.put("target", "RESOLVED");
    body.put("reason", reason);
    HttpResponse<String> response = send("POST", path, body);
    if (response.statusCode() == 409 || response.statusCode() == 404) {
      // A person resolved it or made it obsolete first, or it is gone: nothing is left to resolve.
      LOG.infof(
          "qits-projects answered %d to resolving issue %s, so it is no longer open%s",
          response.statusCode(), issueQualifiedId, detailOf(response.body()));
      return;
    }
    answer("POST", path, response, 200);
  }

  private HttpResponse<String> send(String method, String path, JsonNode body) {
    return send(base(), method, path, body);
  }

  private HttpResponse<String> send(String baseUrl, String method, String path, JsonNode body) {
    String target = baseUrl + path;
    String token =
        bearer
            .token()
            .filter(value -> !value.isBlank())
            .orElseThrow(
                () ->
                    new ProjectDirectoryException(
                        "no machine bearer from the `qits` oidc client (quarkus.oidc-client.qits)"
                            + " to "
                            + method
                            + " "
                            + target
                            + " with"));
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(target))
            .timeout(Duration.ofSeconds(timeoutSeconds))
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/json");
    if (body == null) {
      request.GET();
    } else {
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
    }
    try {
      return client().send(request.build(), HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ProjectDirectoryException("interrupted while calling " + method + " " + target, e);
    } catch (Exception e) {
      throw new ProjectDirectoryException("could not " + method + " " + target + ": " + e, e);
    }
  }

  private static JsonNode answer(
      String method, String path, HttpResponse<String> response, int expected) {
    if (response.statusCode() != expected) {
      throw new ProjectDirectoryException(
          "qits-projects answered "
              + response.statusCode()
              + " to "
              + method
              + " "
              + path
              + detailOf(response.body()));
    }
    try {
      JsonNode node = JSON.readTree(response.body() == null ? "" : response.body());
      if (node == null || !node.isObject()) {
        throw new ProjectDirectoryException(
            method + " " + path + " answered with no JSON object" + detailOf(response.body()));
      }
      return node;
    } catch (ProjectDirectoryException e) {
      throw e;
    } catch (Exception e) {
      throw new ProjectDirectoryException(
          method + " " + path + " answered with no JSON: " + e.getMessage(), e);
    }
  }

  private String base() {
    if (url == null || url.isBlank()) {
      throw new ProjectDirectoryException("no address is configured for qits-projects");
    }
    return url.strip().replaceAll("/+$", "");
  }

  private String releaseBase() {
    if (releaseUrl != null) {
      String configured = releaseUrl.map(String::strip).filter(s -> !s.isBlank()).orElse(null);
      if (configured != null) {
        return configured.replaceAll("/+$", "");
      }
    }
    return base();
  }

  private static String segment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
  }

  private static String detailOf(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }
    String stripped = body.strip();
    return ": "
        + (stripped.length() > DETAIL_MAX_CHARS
            ? stripped.substring(0, DETAIL_MAX_CHARS) + "…"
            : stripped);
  }
}
