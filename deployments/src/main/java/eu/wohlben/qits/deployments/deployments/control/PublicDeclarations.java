package eu.wohlben.qits.deployments.deployments.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * Reads and stores a released version's {@code .config/qits/public.yml} (qits-3262), {@link
 * EgressDeclarations}' mechanism for another file: read at the release tag beside deployments.yml,
 * one row per (application, version). A file that is absent claims nothing; a refused or unreadable
 * one is recorded with its reason and claims nothing. It never fails the deployment.
 */
@ApplicationScoped
public class PublicDeclarations {

  private static final Logger LOG = Logger.getLogger(PublicDeclarations.class);

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final TypeReference<List<String>> PREFIXES = new TypeReference<>() {};

  @Inject SpecSource specs;

  /** Reads {@code path} at {@code version}'s tag and stores what it claims. Never throws. */
  public void record(
      RepositoryRef repository, String applicationName, String version, String path) {
    try {
      String source = path + " of " + applicationName + "@" + version;
      List<String> prefixes = null;
      String refused = null;
      try {
        Optional<String> text = specs.readText(repository, SpecSource.tagRev(version), path);
        prefixes = text.isEmpty() ? List.of() : PublicDeclarationParser.parse(text.get(), source);
      } catch (RuntimeException e) {
        if (SpecException.isRetryable(e) && exists(applicationName, version)) {
          LOG.warnf(
              "Could not read %s again; keeping what that version claimed when it was first read:"
                  + " %s",
              source, e.getMessage());
          return;
        }
        refused = e.getMessage() == null ? e.toString() : e.getMessage();
        LOG.warnf("%s claims no public path — the deployment goes ahead without: %s", source, refused);
      }
      store(applicationName, version, prefixes, refused);
      if (prefixes != null && !prefixes.isEmpty()) {
        LOG.infof("%s claims the public prefixes %s", source, String.join(", ", prefixes));
      }
    } catch (RuntimeException e) {
      LOG.errorf(
          e,
          "Could not record the public declaration of %s@%s; it claims nothing",
          applicationName,
          version);
    }
  }

  public static List<String> prefixesOf(PdPublicDeclaration declaration) {
    if (declaration.claims == null || declaration.claims.isBlank()) {
      return List.of();
    }
    try {
      return JSON.readValue(declaration.claims, PREFIXES);
    } catch (JsonProcessingException e) {
      LOG.warnf("The stored public claims of %s are unreadable: %s", declaration.id, e.getMessage());
      return List.of();
    }
  }

  private boolean exists(String applicationName, String version) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                PdPublicDeclaration.findById(PdPublicDeclaration.idOf(applicationName, version))
                    != null);
  }

  private void store(
      String applicationName, String version, List<String> prefixes, String refused) {
    String json;
    try {
      json = prefixes == null ? null : JSON.writeValueAsString(prefixes);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("could not write the public claims", e);
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              String id = PdPublicDeclaration.idOf(applicationName, version);
              PdPublicDeclaration row = PdPublicDeclaration.findById(id);
              boolean fresh = row == null;
              if (fresh) {
                row = new PdPublicDeclaration();
                row.id = id;
                row.applicationName = applicationName;
                row.version = version;
              }
              row.claims = json;
              row.refused = refused;
              row.readAt = Instant.now();
              if (fresh) {
                row.persist();
              }
            });
  }
}
