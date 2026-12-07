package eu.wohlben.qits.deployments.contracts;

import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.core.model.Interaction;
import au.com.dius.pact.core.model.Pact;
import au.com.dius.pact.core.model.ProviderState;
import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactFilter;
import au.com.dius.pact.provider.junitsupport.loader.PactSource;
import eu.wohlben.qits.deployments.api.SuiteBearers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * <b>Verifies every consumer's pact against the running provider</b>, the way qits-projects-service
 * does.
 *
 * <p>The pacts come off the test classpath: each consumer publishes its pact as a jar holding
 * {@code pacts/<consumer>_qits-deployments-service.json} (repository names on both sides), this repo
 * pins that jar as a test dependency, and qits-maintenance bumps the pin when the consumer releases
 * a changed pact. {@link ClasspathPactLoader} finds them all.
 *
 * <p><b>Pinned today:</b> qits-artifacts-service's pact (its GC plan's pin read),
 * qits-maintenance-service's ({@code DeployedVersions}' pin read), qits-bootstrap-cli's (the
 * platform environment's seed and its first release), qits-orchestrator-service's (the GC's pin
 * and service-client claim reads) and qits-projects-service's (a release's deployment requests and
 * its software-released notice). {@link ClasspathPactLoader#REQUIRED} is true, so a classpath that
 * lost its pinned pacts fails rather than verifying nothing.
 *
 * <p>Each interaction runs against this {@code @QuarkusTest} application over real HTTP, as the
 * caller its door is for ({@code SuiteBearers.forRequest}) when it carries no bearer — exactly as
 * {@link GoldenMasterRecordingTest}'s calls run. Every
 * {@code @State} method delegates to {@link ProviderStates}; {@link #target} fails an unknown state,
 * and an interaction without {@code comments.references.qits-call} or {@code qits-trigger}.
 *
 * <p>The gated states ({@link ProviderStates#GATED}) are filtered out here: this application runs
 * with the gate off, so it never answers 401. {@link
 * GatedConsumerPactVerificationTest} verifies them. An interaction must name a provider state to
 * be verified at all.
 */
@QuarkusTest
@Provider(ConsumerPactVerificationTest.PROVIDER)
@PactSource(ClasspathPactLoader.class)
@PactFilter(ProviderStates.UNGATED_STATES)
class ConsumerPactVerificationTest {

  /** The provider's name in a pact: the repository name, not the application name. */
  static final String PROVIDER = "qits-deployments-service";

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  @Inject ProviderStates states;

  @TestHTTPResource("/")
  URL base;

  @BeforeEach
  void target(PactVerificationContext context, Pact pact, Interaction interaction) {
    String consumer = pact.getConsumer().getName();
    for (ProviderState state : interaction.getProviderStates()) {
      if (!states.names().contains(state.getName())) {
        fail(
            "Consumer '"
                + consumer
                + "' needs the provider state '"
                + state.getName()
                + "' (interaction '"
                + interaction.getDescription()
                + "'), which qits-deployments does not answer for — it answers for "
                + states.names());
      }
    }
    var references = interaction.getComments().get("references");
    for (String key : List.of("qits-call", "qits-trigger")) {
      if (references == null || !references.isObject() || !references.asObject().has(key)) {
        fail(
            "Consumer '"
                + consumer
                + "' interaction '"
                + interaction.getDescription()
                + "' carries no comments.references."
                + key);
      }
    }
    context.setTarget(new HttpTestTarget(base.getHost(), base.getPort()));
  }

  @TestTemplate
  @ExtendWith(PactVerificationInvocationContextProvider.class)
  void consumerPactHolds(PactVerificationContext context, ClassicHttpRequest request) {
    if (!request.containsHeader("Authorization")) {
      // An interaction without a bearer names no caller of its own, so the suite names the one
      // that door is for (epic qits-543, qits-1362) rather than leaning on a forward-auth dev user.
      request.setHeader(
          "Authorization",
          SuiteBearers.forRequest(
              request.getMethod(), request.getRequestUri()));
    }
    context.verifyInteraction();
  }

  // --- the states: each one line into the registry -------------------------------------------

  @AfterEach
  void cleanUp() {
    states.cleanUp();
  }

  @State(ProviderStates.AN_ENVIRONMENT)
  Map<String, String> anEnvironment() {
    return states.params(ProviderStates.AN_ENVIRONMENT);
  }

  @State(ProviderStates.AN_APPLICATION_DEPLOYED)
  Map<String, String> anApplicationDeployed() {
    return states.params(ProviderStates.AN_APPLICATION_DEPLOYED);
  }

  @State(ProviderStates.A_RELEASE_WITH_A_VARIANT)
  Map<String, String> aReleaseWithAVariant() {
    return states.params(ProviderStates.A_RELEASE_WITH_A_VARIANT);
  }

  @State(ProviderStates.A_PROJECT_WITH_DEPLOYMENT_REQUESTS)
  Map<String, String> aProjectWithDeploymentRequests() {
    return states.params(ProviderStates.A_PROJECT_WITH_DEPLOYMENT_REQUESTS);
  }

  @State(ProviderStates.A_PROJECT_WITH_NO_DEPLOYMENT_REQUESTS)
  Map<String, String> aProjectWithNoDeploymentRequests() {
    return states.params(ProviderStates.A_PROJECT_WITH_NO_DEPLOYMENT_REQUESTS);
  }

  @State(ProviderStates.A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS)
  Map<String, String> aReleaseWithNoDeploymentRequests() {
    return states.params(ProviderStates.A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS);
  }

  @State(ProviderStates.A_RELEASE_WITH_ONE_DEPLOYMENT_REQUEST)
  Map<String, String> aReleaseWithOneDeploymentRequest() {
    return states.params(ProviderStates.A_RELEASE_WITH_ONE_DEPLOYMENT_REQUEST);
  }

  @State(ProviderStates.THE_PLATFORM_ENVIRONMENT)
  Map<String, String> thePlatformEnvironment() {
    return states.params(ProviderStates.THE_PLATFORM_ENVIRONMENT);
  }

  @State(ProviderStates.NO_ENVIRONMENT_OF_THE_NAME)
  Map<String, String> noEnvironmentOfTheName() {
    return states.params(ProviderStates.NO_ENVIRONMENT_OF_THE_NAME);
  }

  @State(ProviderStates.A_RELEASED_VERSION)
  Map<String, String> aReleasedVersion() {
    return states.params(ProviderStates.A_RELEASED_VERSION);
  }

  @State(ProviderStates.AN_APPLICATION_WITH_A_ROLLBACK)
  Map<String, String> anApplicationWithARollback() {
    return states.params(ProviderStates.AN_APPLICATION_WITH_A_ROLLBACK);
  }

  @State(ProviderStates.AN_APPLICATION_HOLDING_A_SERVICE_CLIENT)
  Map<String, String> anApplicationHoldingAServiceClient() {
    return states.params(ProviderStates.AN_APPLICATION_HOLDING_A_SERVICE_CLIENT);
  }

  @State(ProviderStates.AN_APPLICATION_WITH_SETTINGS)
  Map<String, String> anApplicationWithSettings() {
    return states.params(ProviderStates.AN_APPLICATION_WITH_SETTINGS);
  }

  @State(ProviderStates.AN_APPLICATION_WITH_CHANGED_SETTINGS)
  Map<String, String> anApplicationWithChangedSettings() {
    return states.params(ProviderStates.AN_APPLICATION_WITH_CHANGED_SETTINGS);
  }

  @State(ProviderStates.A_DEPLOYMENT_REQUEST)
  Map<String, String> aDeploymentRequest() {
    return states.params(ProviderStates.A_DEPLOYMENT_REQUEST);
  }

  @State(ProviderStates.A_HELD_DEPLOYMENT_REQUEST)
  Map<String, String> aHeldDeploymentRequest() {
    return states.params(ProviderStates.A_HELD_DEPLOYMENT_REQUEST);
  }

  @State(ProviderStates.A_HELD_DEPLOYMENT_REQUEST_FOR_DECLINE)
  Map<String, String> aHeldDeploymentRequestForDecline() {
    return states.params(ProviderStates.A_HELD_DEPLOYMENT_REQUEST_FOR_DECLINE);
  }

  @State(ProviderStates.AN_APPLICATION_RUNNING)
  Map<String, String> anApplicationRunning() {
    return states.params(ProviderStates.AN_APPLICATION_RUNNING);
  }

  @State(ProviderStates.AN_APPLICATION_WITH_A_FAILED_DEPLOYMENT)
  Map<String, String> anApplicationWithAFailedDeployment() {
    return states.params(ProviderStates.AN_APPLICATION_WITH_A_FAILED_DEPLOYMENT);
  }

  @State(ProviderStates.A_DECOMMISSIONED_APPLICATION)
  Map<String, String> aDecommissionedApplication() {
    return states.params(ProviderStates.A_DECOMMISSIONED_APPLICATION);
  }

  @State(ProviderStates.A_SERVICE_LINKED_INTO_AN_ENVIRONMENT)
  Map<String, String> aServiceLinkedIntoAnEnvironment() {
    return states.params(ProviderStates.A_SERVICE_LINKED_INTO_AN_ENVIRONMENT);
  }

  @State(ProviderStates.AN_ENVIRONMENT_TO_TEAR_DOWN)
  Map<String, String> anEnvironmentToTearDown() {
    return states.params(ProviderStates.AN_ENVIRONMENT_TO_TEAR_DOWN);
  }

  @State(ProviderStates.AN_APPLICATION_HOLDING_A_DATABASE)
  Map<String, String> anApplicationHoldingADatabase() {
    return states.params(ProviderStates.AN_APPLICATION_HOLDING_A_DATABASE);
  }

  @State(ProviderStates.A_FINISHED_DATABASE_MOVE)
  Map<String, String> aFinishedDatabaseMove() {
    return states.params(ProviderStates.A_FINISHED_DATABASE_MOVE);
  }

  @State(ProviderStates.A_RUNNING_DATABASE_MOVE)
  Map<String, String> aRunningDatabaseMove() {
    return states.params(ProviderStates.A_RUNNING_DATABASE_MOVE);
  }

  @State(ProviderStates.A_CLEAN_SPLIT)
  Map<String, String> aCleanSplit() {
    return states.params(ProviderStates.A_CLEAN_SPLIT);
  }

  @State(ProviderStates.A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT)
  Map<String, String> aPrivateServiceWhoseResolversDrift() {
    return states.params(ProviderStates.A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT);
  }

  @State(ProviderStates.A_BRIDGED_SERVICE)
  Map<String, String> aBridgedService() {
    return states.params(ProviderStates.A_BRIDGED_SERVICE);
  }

  @State(ProviderStates.TWO_EDGES_WITH_ROUTES)
  Map<String, String> twoEdgesWithRoutes() {
    return states.params(ProviderStates.TWO_EDGES_WITH_ROUTES);
  }

  @State(ProviderStates.TWO_EDGES_HOLDING_THEIR_ROUTE_TABLES)
  Map<String, String> twoEdgesHoldingTheirRouteTables() {
    return states.params(ProviderStates.TWO_EDGES_HOLDING_THEIR_ROUTE_TABLES);
  }

  @State(ProviderStates.AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE)
  Map<String, String> anEgressGrantTableWithOneRoute() {
    return states.params(ProviderStates.AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE);
  }

  @State(ProviderStates.A_PUBLIC_CLAIM_TABLE_WITH_ONE_CLAIM)
  Map<String, String> aPublicClaimTableWithOneClaim() {
    return states.params(ProviderStates.A_PUBLIC_CLAIM_TABLE_WITH_ONE_CLAIM);
  }

  @State(ProviderStates.AN_EMPTY_EGRESS_GRANT_TABLE)
  Map<String, String> anEmptyEgressGrantTable() {
    return states.params(ProviderStates.AN_EMPTY_EGRESS_GRANT_TABLE);
  }

  @State(ProviderStates.AN_EGRESS_GRANT_TABLE_WITH_A_PROJECT_ROUTE)
  Map<String, String> anEgressGrantTableWithAProjectRoute() {
    return states.params(ProviderStates.AN_EGRESS_GRANT_TABLE_WITH_A_PROJECT_ROUTE);
  }
}
