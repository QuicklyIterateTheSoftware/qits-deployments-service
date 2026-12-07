package eu.wohlben.qits.deployments.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventEnvelope;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The deploy lifecycle's four events, on the wire. Plain JUnit — an event class is data, and the
 * serializer it is asserted against builds its own mapper precisely so no container is needed to
 * know what it emits.
 *
 * <p>These assertions are the contract every consumer is written against, so a change here that is
 * not also a change there is a cross-repo break rather than a refactor.
 */
class DeployEventsTest {

  /** The released coordinate — the tag the image carries, and what a deployment is identified by. */
  private static final String VERSION = "2026.812.90042";

  /** The commit the released tag resolved to: the trace edge, and nullable on the wire. */
  private static final String SHA = "a".repeat(40);
  private static final Instant QUEUED = Instant.parse("2026-08-12T09:00:00Z");
  private static final Instant STARTED = Instant.parse("2026-08-12T09:00:01Z");
  private static final Instant FINISHED = Instant.parse("2026-08-12T09:00:42Z");

  private static DeploymentQueued aQueued() {
    return new DeploymentQueued(
        "d-1", "qits-gateway", "env-1", "dev", VERSION, SHA, "run-1", QUEUED);
  }

  private static DeploymentStarted aStarted() {
    return new DeploymentStarted(
        "d-1", "qits-gateway", "env-1", "dev", VERSION, SHA, "run-1", STARTED);
  }

  private static DeploymentActive anActive() {
    return new DeploymentActive(
        "d-1", "qits-gateway", "env-1", "dev", VERSION, SHA, "run-1",
        "qits-pd-dev-qits-gateway-d1", FINISHED);
  }

  private static DeploymentFailed aFailed() {
    return new DeploymentFailed(
        "d-1", "qits-gateway", "env-1", "dev", VERSION, SHA, "run-1", "FAILED",
        "container exited 1", FINISHED);
  }

  private static final Instant DECLINED = Instant.parse("2026-08-12T10:00:00Z");

  private static DeploymentRequestDeclined aDeclined() {
    return new DeploymentRequestDeclined(
        "r-1", "qits-gateway-rr-7", "qits-gateway", "dev", VERSION, "alice", "wrong change",
        DECLINED);
  }

  private static final Instant REQUESTED = Instant.parse("2026-08-12T11:00:00Z");

  private static ApplicationRollbackRequested aRollback() {
    return new ApplicationRollbackRequested(
        "qits-gateway", "env-1", "dev", VERSION, "2026.811.90000", "alice", "the new one 500s",
        "d-1", REQUESTED);
  }

  @Test
  void everySignatureIsTheClassNameAndTheNameFollowsIt() {
    for (QitsEvent event :
        List.of(aQueued(), aStarted(), anActive(), aFailed(), aDeclined(), aRollback())) {
      assertEquals(event.getClass().getSimpleName(), event.signature());
      assertEquals(event.signature(), event.name());
    }
  }

  @Test
  void occurredAtIsTheRowsOwnTimestampRatherThanThePublishMoment() {
    assertEquals(QUEUED, aQueued().occurredAt());
    assertEquals(STARTED, aStarted().occurredAt());
    assertEquals(FINISHED, anActive().occurredAt());
    assertEquals(FINISHED, aFailed().occurredAt());
    assertEquals(DECLINED, aDeclined().occurredAt());
    assertEquals(REQUESTED, aRollback().occurredAt());
  }

  @Test
  void theEventIdIsAV4GeneratedOnceAndStableThereafter() {
    DeploymentQueued event = aQueued();

    UUID first = event.eventId();
    assertEquals(7, first.version(), "the idempotency key is minted (v7), not derived");
    assertSame(first, event.eventId());
    // Two deployments of the same facts are two occurrences and must not collide on one id.
    assertNotEquals(first, aQueued().eventId());
  }

  @Test
  void theQueuedEnvelopeIsThePlansShape() {
    EventEnvelope envelope = EventEnvelope.of(aQueued());
    JsonNode json = CanonicalJson.parse(CanonicalJson.envelope(envelope));

    // Exactly the old key set, or it plus onBehalfOf and originTraceId (qits-2701, qits-2730).
    EnvelopeKeys.assertThePlansKeys(json);
    assertEquals("DeploymentQueued", json.get("name").asText());
    assertEquals("2026-08-12T09:00:00Z", json.get("occurredAt").asText());
    assertEquals(
        "{\"applicationName\":\"qits-gateway\",\"commitSha\":\""
            + SHA
            + "\",\"deploymentId\":\"d-1\",\"environmentId\":\"env-1\","
            + "\"environmentName\":\"dev\",\"queuedAt\":\"2026-08-12T09:00:00Z\","
            + "\"runId\":\"run-1\",\"version\":\""
            + VERSION
            + "\"}",
        json.get("payload").asText());
  }

  @Test
  void theIdentityTravelsInTheEnvelopeAndNeverInThePayload() {
    DeploymentActive event = anActive();

    String payload = CanonicalJson.payload(event);

    assertFalse(payload.contains("eventId"), payload);
    assertFalse(payload.contains(event.eventId().toString()), payload);
    assertFalse(payload.contains("\"occurredAt\""), payload);
    assertFalse(payload.contains("signature"), payload);
  }

  @Test
  void aPlatformPlaneDeploymentOmitsTheTierRatherThanNullingIt() {
    // Both nulls are the statement "this belongs to no tier", and an absent field is not written as
    // an explicit null.
    DeploymentActive platform =
        new DeploymentActive(
            "d-2", "qits-platform-idp", null, null, VERSION, SHA, "run-2",
            "qits-pd-qits-platform-idp-d2", FINISHED);

    String payload = CanonicalJson.payload(platform);

    assertFalse(payload.contains("environmentId"), payload);
    assertFalse(payload.contains("environmentName"), payload);
    assertFalse(payload.contains("null"), payload);
    assertTrue(payload.contains("\"containerName\":\"qits-pd-qits-platform-idp-d2\""), payload);
  }

  @Test
  void aFailureWithNoDetailOmitsIt() {
    DeploymentFailed bare =
        new DeploymentFailed(
            "d-3", "qits-gateway", "env-1", "dev", VERSION, SHA, null, "IMAGE_MISSING", null,
            FINISHED);

    String payload = CanonicalJson.payload(bare);

    assertFalse(payload.contains("detail"), payload);
    assertFalse(payload.contains("runId"), payload);
    assertTrue(payload.contains("\"status\":\"IMAGE_MISSING\""), payload);
  }

  @Test
  void aSubscriberReadsEveryPayloadBackIntoItsEvent() {
    DeploymentQueued queued =
        CanonicalJson.payloadTo(CanonicalJson.payload(aQueued()), DeploymentQueued.class);
    assertEquals("d-1", queued.deploymentId());
    assertEquals("qits-gateway", queued.applicationName());
    assertEquals("dev", queued.environmentName());
    assertEquals(QUEUED, queued.occurredAt());

    DeploymentStarted started =
        CanonicalJson.payloadTo(CanonicalJson.payload(aStarted()), DeploymentStarted.class);
    assertEquals(STARTED, started.occurredAt());

    DeploymentActive active =
        CanonicalJson.payloadTo(CanonicalJson.payload(anActive()), DeploymentActive.class);
    assertEquals("qits-pd-dev-qits-gateway-d1", active.containerName());
    assertEquals(VERSION, active.version());
    assertEquals(SHA, active.commitSha());

    DeploymentFailed failed =
        CanonicalJson.payloadTo(CanonicalJson.payload(aFailed()), DeploymentFailed.class);
    assertEquals("FAILED", failed.status());
    assertEquals("container exited 1", failed.detail());
    assertEquals(FINISHED, failed.occurredAt());
  }

  @Test
  void anActiveEventCarriesTheCompleteResolvedEndpointSnapshot() {
    DeploymentActive active =
        new DeploymentActive(
            "d-1",
            "qits-refinement",
            "env-1",
            "dev",
            VERSION,
            SHA,
            "run-1",
            "dev-qits-refinement",
            FINISHED,
            "refinement",
            "/refinement/q/swagger-ui",
            List.of(
                new NavigationEntry("services.details", "Refinement", 3),
                new NavigationEntry("platform", "Refinement", 1)),
            List.of(
                new DeploymentEndpoint("/refinement", "dev-qits-refinement", 8080),
                new DeploymentEndpoint("/refinement/api", "dev-qits-refinement", 8080)));

    String payload = CanonicalJson.payload(active);
    assertTrue(payload.contains("\"path\":\"/refinement\""), payload);
    assertTrue(payload.contains("\"upstreamHost\":\"dev-qits-refinement\""), payload);
    assertTrue(payload.contains("\"upstreamPort\":8080"), payload);
    // The host is one LABEL and the navigation is the application's, not a route's.
    assertTrue(payload.contains("\"browserHost\":\"refinement\""), payload);
    // An entry with no subpath spells exactly what it always did — the field is omitted, so every
    // consumer that predates it reads the entry it always read.
    assertTrue(
        payload.contains("{\"label\":\"Refinement\",\"position\":3,\"slot\":\"services.details\"}"),
        payload);
    assertFalse(payload.contains("navigationLabel"), payload);
    // The api-docs path is a PATH, never an origin — the edge composes the authority around it.
    assertTrue(payload.contains("\"apiDocsPath\":\"/refinement/q/swagger-ui\""), payload);

    DeploymentActive decoded = CanonicalJson.payloadTo(payload, DeploymentActive.class);
    assertEquals(active.endpoints(), decoded.endpoints());
    assertEquals(active.navigation(), decoded.navigation());
    assertEquals("refinement", decoded.browserHost());
    assertEquals("/refinement/q/swagger-ui", decoded.apiDocsPath());
  }

  @Test
  void aNavigationEntryCarriesItsSubpathAndAnOlderFrameReadsBackWithout() {
    DeploymentActive active =
        new DeploymentActive(
            "d-1",
            "qits-refinement",
            "env-1",
            "dev",
            VERSION,
            SHA,
            "run-1",
            "dev-qits-refinement",
            FINISHED,
            "refinement",
            null,
            List.of(new NavigationEntry("services.details", "Api Docs", 6, "api-docs")),
            List.of(new DeploymentEndpoint("/refinement", "dev-qits-refinement", 8080)));

    String payload = CanonicalJson.payload(active);
    assertTrue(payload.contains("\"subpath\":\"api-docs\""), payload);
    assertFalse(payload.contains("apiDocsPath"), payload);

    DeploymentActive decoded = CanonicalJson.payloadTo(payload, DeploymentActive.class);
    assertEquals("api-docs", decoded.navigation().get(0).subpath());

    // A frame written before either field existed reads back as the null both records normalize:
    // the shape every already-recorded event on the log has.
    DeploymentActive old =
        CanonicalJson.payloadTo(
            payload
                .replace("\"subpath\":\"api-docs\",", "")
                .replace(",\"subpath\":\"api-docs\"", ""),
            DeploymentActive.class);
    assertEquals(null, old.navigation().get(0).subpath());
    assertEquals(null, old.apiDocsPath());
  }

  @Test
  void anApplicationWithNoHostOfItsOwnOmitsItAndSaysSoAboutItsNavigation() {
    // The common answer, and both halves matter: an omitted host is an application reached under
    // its path prefix, and an explicit empty list is "this deployment creates no menu option" —
    // which a consumer replaces its own state with rather than reading as an older publisher.
    String payload = CanonicalJson.payload(anActive());

    assertFalse(payload.contains("browserHost"), payload);
    assertTrue(payload.contains("\"navigation\":[]"), payload);
  }

  @Test
  void aReleaseWithNoResolvedCommitOmitsTheShaAndStillCarriesItsVersion() {
    // The 404 case: a repository that carries no deployments.yml gets the defaults and no commit,
    // because a missing blob says nothing about where the tag points. The VERSION is the
    // coordinate and is always there; the sha is a trace edge and is absent rather than null.
    DeploymentActive noCommit =
        new DeploymentActive(
            "d-4", "qits-oci-postgresql", "env-1", "dev", VERSION, null, "run-4",
            "qits-pd-dev-qits-oci-postgresql-d4", FINISHED);

    String payload = CanonicalJson.payload(noCommit);

    assertFalse(payload.contains("commitSha"), payload);
    assertTrue(payload.contains("\"version\":\"" + VERSION + "\""), payload);
  }

  @Test
  void anActiveEventWithNoRoutesStillPublishesAnExplicitEmptySnapshot() {
    String payload = CanonicalJson.payload(anActive());

    // Omission would be ambiguous to the edge: it could mean an older publisher, or it could mean
    // that this successful deployment removed all routes. The wire must say the latter explicitly.
    assertTrue(payload.contains("\"endpoints\":[]"), payload);
  }

  // --- exposure (qits-1976) ----------------------------------------------------------------------

  @Test
  void anActiveEventThatNamesNoExposureIsPublicOnTheWire() {
    String payload = CanonicalJson.payload(anActive());
    assertTrue(payload.contains("\"exposure\":\"public\""), payload);
    assertEquals(DeploymentActive.PUBLIC, anActive().exposure());
  }

  @Test
  void theExposureRidesTheActiveEventAndRoundTrips() {
    DeploymentActive hidden =
        new DeploymentActive(
            "d-5", "qits-stt", "env-1", "dev", VERSION, SHA, "run-5", "dev-qits-stt", FINISHED,
            null, null, List.of(), List.of(), "private");

    String payload = CanonicalJson.payload(hidden);

    assertTrue(payload.contains("\"exposure\":\"private\""), payload);
    assertEquals(
        "private", CanonicalJson.payloadTo(payload, DeploymentActive.class).exposure());
  }

  @Test
  void aFrameRecordedBeforeTheFieldExistedReadsAsPublic() {
    // Every frame on the log before this epic: no `exposure` key at all.
    String recorded =
        CanonicalJson.payload(anActive()).replace(",\"exposure\":\"public\"", "")
            .replace("\"exposure\":\"public\",", "");
    assertFalse(recorded.contains("exposure"), recorded);

    assertEquals("public", CanonicalJson.payloadTo(recorded, DeploymentActive.class).exposure());
  }

  // --- ingress and publicName (qits-3260, qits-3262) --------------------------------------------

  @Test
  void anEdgeRoutedActiveEventCarriesNeitherAccessField() {
    String payload = CanonicalJson.payload(anActive());
    assertFalse(payload.contains("ingress"), payload);
    assertFalse(payload.contains("publicName"), payload);
    assertFalse(
        CanonicalJson.payload(anActive().withAccess("edge", false)).contains("ingress"),
        "edge is the default and travels as nothing");
    assertEquals("edge", CanonicalJson.payloadTo(payload, DeploymentActive.class).ingressOrEdge());
  }

  @Test
  void aDirectActiveEventCarriesIngressAndPublicNameLastAndRoundTrips() {
    DeploymentActive direct = anActive().withProjectId("qits").withAccess("direct", true);
    String payload = CanonicalJson.payload(direct);
    assertTrue(payload.contains("\"ingress\":\"direct\""), payload);
    assertTrue(payload.contains("\"publicName\":true"), payload);
    DeploymentActive read = CanonicalJson.payloadTo(payload, DeploymentActive.class);
    assertEquals("direct", read.ingress());
    assertEquals(Boolean.TRUE, read.publicName());
    assertEquals("qits", read.projectId());
    // withProjectId keeps what withAccess set, whichever runs first.
    assertEquals("direct", direct.withProjectId("other").ingress());
  }

  @Test
  void aMainDeploymentNamesNoVariantAndAVariantNamesItself() {
    assertFalse(CanonicalJson.payload(anActive()).contains("variant"));
    assertFalse(CanonicalJson.payload(aFailed()).contains("variant"));

    DeploymentActive active =
        new DeploymentActive(
            "d-6", "qits-edge-private", "env-1", "dev", VERSION, SHA, "run-6",
            "dev-qits-edge-private", FINISHED, null, null, List.of(), List.of(), "both", "private");
    DeploymentFailed failed =
        new DeploymentFailed(
            "d-7", "qits-edge-private", "env-1", "dev", VERSION, SHA, "run-6", "FAILED",
            "variant private unusable", FINISHED, "private");

    String activePayload = CanonicalJson.payload(active);
    assertTrue(activePayload.contains("\"variant\":\"private\""), activePayload);
    assertTrue(activePayload.contains("\"exposure\":\"both\""), activePayload);
    assertTrue(CanonicalJson.payload(failed).contains("\"variant\":\"private\""));
    assertEquals(
        "private", CanonicalJson.payloadTo(activePayload, DeploymentActive.class).variant());
    assertEquals(
        "private",
        CanonicalJson.payloadTo(CanonicalJson.payload(failed), DeploymentFailed.class).variant());
  }

  // --- decline (qits-2271) -----------------------------------------------------------------------

  @Test
  void theDeclinedPayloadIsTheRequestsShapeAndItsSignatureIsItsName() {
    assertEquals("DeploymentRequestDeclined", aDeclined().signature());
    assertEquals(
        "{\"appName\":\"qits-gateway\",\"declinedAt\":\"2026-08-12T10:00:00Z\","
            + "\"declinedBy\":\"alice\",\"deploymentRequestId\":\"r-1\","
            + "\"environment\":\"dev\",\"note\":\"wrong change\","
            + "\"releaseRequestQualifiedId\":\"qits-gateway-rr-7\",\"version\":\""
            + VERSION
            + "\"}",
        CanonicalJson.payload(aDeclined()));
  }

  @Test
  void aDeclineWithNoNoteOmitsItAndReadsBack() {
    DeploymentRequestDeclined bare =
        new DeploymentRequestDeclined(
            "r-2", "qits-gateway-rr-7", "qits-gateway", "dev", VERSION, "alice", null, DECLINED);

    String payload = CanonicalJson.payload(bare);
    assertFalse(payload.contains("note"), payload);

    DeploymentRequestDeclined decoded =
        CanonicalJson.payloadTo(payload, DeploymentRequestDeclined.class);
    assertEquals("r-2", decoded.deploymentRequestId());
    assertEquals("qits-gateway-rr-7", decoded.releaseRequestQualifiedId());
    assertEquals("alice", decoded.declinedBy());
    assertEquals(null, decoded.note());
    assertEquals(DECLINED, decoded.occurredAt());
  }

  // --- rollback (qits-2779) ----------------------------------------------------------------------

  @Test
  void theRollbackPayloadIsTheDecisionsShapeAndCarriesNoIdentity() {
    assertEquals("ApplicationRollbackRequested", aRollback().signature());
    assertEquals(
        "{\"applicationName\":\"qits-gateway\",\"deploymentId\":\"d-1\","
            + "\"environmentId\":\"env-1\",\"environmentName\":\"dev\","
            + "\"fromVersion\":\""
            + VERSION
            + "\",\"reason\":\"the new one 500s\",\"requestedAt\":\"2026-08-12T11:00:00Z\","
            + "\"requestedBy\":\"alice\",\"toVersion\":\"2026.811.90000\"}",
        CanonicalJson.payload(aRollback()));
  }

  @Test
  void aRollbackByNobodyNamedOmitsTheCallerAndReadsBack() {
    ApplicationRollbackRequested bare =
        new ApplicationRollbackRequested(
            "qits-gateway", "env-1", "dev", VERSION, "2026.811.90000", null, "broken", "d-1",
            REQUESTED);

    String payload = CanonicalJson.payload(bare);
    assertFalse(payload.contains("requestedBy"), payload);

    ApplicationRollbackRequested decoded =
        CanonicalJson.payloadTo(payload, ApplicationRollbackRequested.class);
    assertEquals("qits-gateway", decoded.applicationName());
    assertEquals(VERSION, decoded.fromVersion());
    assertEquals("2026.811.90000", decoded.toVersion());
    assertEquals("broken", decoded.reason());
    assertEquals(null, decoded.requestedBy());
    assertEquals(REQUESTED, decoded.occurredAt());
  }

  // --- the project (qits-2907) ------------------------------------------------------------------

  @Test
  void everyDeploymentEventCarriesItsProjectSlugUnderTheKeyTheEventsStoreFiltersBy() {
    List<QitsEvent> events =
        List.of(
            aQueued().withProjectId("qits"),
            aStarted().withProjectId("qits"),
            anActive().withProjectId("qits"),
            aFailed().withProjectId("qits"),
            aDeclined().withProjectId("qits"),
            aRollback().withProjectId("qits"));
    for (QitsEvent event : events) {
      String payload = CanonicalJson.payload(event);
      // listEvents?attr=projectid=qits matches lower(payload) like '%"projectid":"qits"%'.
      assertTrue(payload.toLowerCase().contains("\"projectid\":\"qits\""), payload);
      assertEquals(
          "qits",
          CanonicalJson.parse(payload).get("projectId").asText(),
          event.signature() + " " + payload);
    }
  }

  @Test
  void anEventOfNoProjectOmitsTheKeyAndTheWitherKeepsEverythingElse() {
    for (QitsEvent event :
        List.<QitsEvent>of(aQueued(), aStarted(), anActive(), aFailed(), aDeclined(), aRollback())) {
      assertFalse(CanonicalJson.payload(event).contains("projectId"), event.signature());
    }
    DeploymentActive active = anActive();
    DeploymentActive named = active.withProjectId("qits");
    assertSame(active.eventId(), named.eventId());
    assertEquals(active.withProjectId(null), active);

    DeploymentQueued read =
        CanonicalJson.payloadTo(
            CanonicalJson.payload(aQueued().withProjectId("qits")), DeploymentQueued.class);
    assertEquals("qits", read.projectId());
    assertEquals("d-1", read.deploymentId());
  }
}
