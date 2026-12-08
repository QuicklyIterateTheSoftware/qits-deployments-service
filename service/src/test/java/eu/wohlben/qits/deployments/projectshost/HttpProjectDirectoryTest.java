package eu.wohlben.qits.deployments.projectshost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.deployments.deployments.control.ProjectDirectory;
import eu.wohlben.qits.deployments.deployments.control.ProjectDirectoryException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpProjectDirectory} against a local server: the projects from qits-projects, the
 * wrapper and a repository's name from the githost (qits-3387), and every failure as a {@link
 * ProjectDirectoryException}. The providers' own recordings are {@code Contracts.PROJECTS} and
 * {@code Contracts.GITHOST}.
 */
class HttpProjectDirectoryTest {

  static final String PROJECT = "00000000-0000-4000-8000-000000000001";
  static final String WRAPPER = "00000000-0000-4000-8000-000000000005";
  static final String OTHER = "00000000-0000-4000-8000-000000000003";

  record Answer(int status, String body) {}

  HttpServer server;
  final List<String> requests = new CopyOnWriteArrayList<>();
  final Map<String, Answer> answers = new ConcurrentHashMap<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getRawPath();
          requests.add(
              exchange.getRequestMethod() + " " + path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
          Answer answer = answers.getOrDefault(path, new Answer(404, "{\"error\":\"no-such-repository\"}"));
          byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
          if (body.length > 0) {
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  HttpProjectDirectory directory() {
    return ProjectDirectories.at(base() + "/projects/api/", base() + "/");
  }

  void answer(String path, int status, String body) {
    answers.put(path, new Answer(status, body));
  }

  static String entry(String id, String name) {
    return "{\"repository\":{\"id\":\"" + id + "\",\"name\":" + (name == null ? "null" : "\"" + name + "\"")
        + ",\"projectId\":\"" + PROJECT + "\"},\"declared\":true}";
  }

  // --- the projects, from qits-projects -----------------------------------------------------------

  @Test
  void theProjectsAreReadFromQitsProjects() {
    answer(
        "/projects/api/projects",
        200,
        "{\"entries\":[{\"project\":{\"id\":\"" + PROJECT + "\",\"slug\":\"qits\"}},{\"project\":{}}]}");

    assertEquals(List.of(new ProjectDirectory.Project(PROJECT, "qits")), directory().projects());
    assertEquals(List.of("GET /projects/api/projects Bearer " + ProjectDirectories.BEARER), requests);
  }

  @Test
  void aProjectListingWithoutEntriesIsRefused() {
    answer("/projects/api/projects", 200, "{}");
    ProjectDirectoryException e = assertThrows(ProjectDirectoryException.class, () -> directory().projects());
    assertTrue(e.getMessage().contains("without `entries`"), e.getMessage());
  }

  // --- the wrapper, from the githost ----------------------------------------------------------------

  @Test
  void theWrapperIsReadFromTheGithostWithItsNameOffItsEntry() {
    answer(
        "/githost/api/projects/" + PROJECT + "/repositories",
        200,
        "{\"repositories\":[],\"entries\":[" + entry(OTHER, "qits-ci-service") + "," + entry(WRAPPER, "contract-qits")
            + "],\"wrapper\":{\"repositoryId\":\"" + WRAPPER + "\",\"branch\":\"main\",\"entries\":[]}}");

    assertEquals(Optional.of(new ProjectDirectory.Wrapper(WRAPPER, "contract-qits")), directory().wrapperOf(PROJECT));
    assertEquals(
        List.of("GET /githost/api/projects/" + PROJECT + "/repositories Bearer " + ProjectDirectories.BEARER),
        requests);
  }

  @Test
  void aWrapperWithNoEntryHasNoName() {
    answer(
        "/githost/api/projects/" + PROJECT + "/repositories",
        200,
        "{\"entries\":[" + entry(OTHER, "qits-ci-service") + "],\"wrapper\":{\"repositoryId\":\"" + WRAPPER + "\"}}");

    assertEquals(Optional.of(new ProjectDirectory.Wrapper(WRAPPER, null)), directory().wrapperOf(PROJECT));
  }

  @Test
  void aProjectWithNoWrapperHasNone() {
    answer("/githost/api/projects/" + PROJECT + "/repositories", 200, "{\"entries\":[],\"wrapper\":null}");
    assertEquals(Optional.empty(), directory().wrapperOf(PROJECT));
  }

  @Test
  void theProjectIdIsOnePathSegment() {
    answer("/githost/api/projects/a%20b%2Fc/repositories", 200, "{\"entries\":[],\"wrapper\":null}");
    assertEquals(Optional.empty(), directory().wrapperOf("a b/c"));
    assertEquals(1, requests.size());
  }

  @Test
  void aWrapperReadTheGithostRefusesIsAFailure() {
    answer("/githost/api/projects/" + PROJECT + "/repositories", 503, "x".repeat(400));
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory().wrapperOf(PROJECT));
    assertTrue(e.getMessage().startsWith("the githost answered 503 to GET " + base() + "/githost/api/"), e.getMessage());
    assertTrue(e.getMessage().endsWith("x".repeat(HttpProjectDirectory.DETAIL_MAX_CHARS) + "…"), "the detail is cut");
  }

  // --- a repository's name, from the githost --------------------------------------------------------

  @Test
  void aRepositoryNameIsReadFromTheGithost() {
    answer(
        "/githost/api/repository-records/" + WRAPPER,
        200,
        "{\"repository\":{\"id\":\"" + WRAPPER + "\",\"name\":\"contract-qits\",\"shortSlug\":null}}");

    assertEquals("contract-qits", directory().repositoryName(WRAPPER));
    assertEquals(
        List.of("GET /githost/api/repository-records/" + WRAPPER + " Bearer " + ProjectDirectories.BEARER), requests);
  }

  @Test
  void anUnknownRepositoryIsAFailure() {
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory().repositoryName(WRAPPER));
    assertTrue(e.getMessage().startsWith("the githost answered 404"), e.getMessage());
    assertTrue(e.getMessage().endsWith(": {\"error\":\"no-such-repository\"}"), e.getMessage());
  }

  @Test
  void aRowWithNoNameIsAFailure() {
    answer("/githost/api/repository-records/" + WRAPPER, 200, "{\"repository\":{\"id\":\"" + WRAPPER + "\",\"name\":null}}");
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory().repositoryName(WRAPPER));
    assertTrue(e.getMessage().endsWith("without `repository.name`"), e.getMessage());
  }

  @Test
  void aMalformedAnswerIsAFailure() {
    answer("/githost/api/repository-records/" + WRAPPER, 200, "not json");
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory().repositoryName(WRAPPER));
    assertTrue(e.getMessage().contains("answered with no JSON"), e.getMessage());
  }

  @Test
  void anAnswerThatIsNoObjectIsAFailure() {
    answer("/githost/api/repository-records/" + WRAPPER, 200, "[]");
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory().repositoryName(WRAPPER));
    assertTrue(e.getMessage().contains("answered with no JSON object: []"), e.getMessage());
  }

  @Test
  void anEmptyAnswerIsAFailure() {
    answer("/githost/api/repository-records/" + WRAPPER, 200, "");
    assertThrows(ProjectDirectoryException.class, () -> directory().repositoryName(WRAPPER));
  }

  @Test
  void aGithostThatIsDownIsAFailure() throws IOException {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    HttpProjectDirectory down = ProjectDirectories.githostAt("http://127.0.0.1:" + closed);
    ProjectDirectoryException e = assertThrows(ProjectDirectoryException.class, () -> down.repositoryName(WRAPPER));
    assertTrue(e.getMessage().startsWith("could not GET http://127.0.0.1:" + closed), e.getMessage());
    assertThrows(ProjectDirectoryException.class, () -> down.wrapperOf(PROJECT));
  }

  @Test
  void anInterruptedReadIsAFailureAndKeepsTheInterrupt() {
    Thread.currentThread().interrupt();
    try {
      ProjectDirectoryException e =
          assertThrows(ProjectDirectoryException.class, () -> directory().repositoryName(WRAPPER));
      assertTrue(e.getMessage().startsWith("interrupted while calling GET"), e.getMessage());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  // --- configuration and bearer ------------------------------------------------------------------------

  @Test
  void noGithostAddressIsAFailureNamingTheGithost() {
    HttpProjectDirectory directory = ProjectDirectories.at(base() + "/projects/api", " ");
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory.repositoryName(WRAPPER));
    assertEquals("no address is configured for the githost", e.getMessage());
    assertTrue(requests.isEmpty());
  }

  @Test
  void noProjectsAddressIsAFailureNamingQitsProjects() {
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> ProjectDirectories.githostAt(base()).projects());
    assertEquals("no address is configured for qits-projects", e.getMessage());
  }

  @Test
  void noBearerIsAFailureBeforeAnyCall() {
    HttpProjectDirectory directory = directory();
    directory.bearer = () -> Optional.of(" ");
    ProjectDirectoryException e =
        assertThrows(ProjectDirectoryException.class, () -> directory.repositoryName(WRAPPER));
    assertTrue(e.getMessage().startsWith("no machine bearer"), e.getMessage());
    assertTrue(requests.isEmpty());
  }
}
